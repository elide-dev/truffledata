# gRPC services with TruffleData

**Experimental since 0.33.0.** The [Health example](../samples/grpc/)
runs an unmodified generated client against unary and server-streaming JavaScript
handlers. [StreamingRows](../samples/grpc/StreamingRows.java) adds client streaming
and bidirectional calls. The host selects the guest language, execution policy and socket provider.

| Package | Role |
| --- | --- |
| `dev.elide:truffledata-grpc` | Public grpc-java server adapter and optional native frame helpers |
| `dev.elide:truffledata-grpc-bindings` | Transitive Myna bindings for FFM and static Native Image |
| `dev.elide:truffledata-protobuf-runtime` | Transport-independent plans and handlers |
| `dev.elide:truffledata-protobuf` | Optional guest reply snapshots |
| `dev.elide:truffledata-truffle` | Optional guest views of decoded rows |
| [`truffledata-grpc` Rust crate](../grpc/native/) | Incremental message framing for a host delivering HTTP/2 DATA |

Use JDK 25. The adapter depends on grpc-api. The application supplies a server
transport and any generated stubs, guest engine and protobuf-java dependency.
Import the [BOM and repositories](../README.md#choose-an-artifact) and add
`implementation("dev.elide:truffledata-grpc")`. The BOM aligns both Java
artifacts. For a Rust host, download the matching
[0.33.0 crate](https://github.com/elide-dev/truffledata/releases/download/v0.33.0/truffledata-grpc-0.33.0.crate)
and verify it against the signed release checksums. Extract it with
`tar -xzf truffledata-grpc-0.33.0.crate` and add
`truffledata-grpc = { path = "truffledata-grpc-0.33.0" }` to your Cargo
dependencies. The crate is distributed through GitHub releases.

## Use a grpc-java server

Create one [RPC plan](RPC.md) per registration. In builds with separate
Truffle bindings, add `truffledata-protobuf` and `truffledata-truffle`
for the guest bridge. Import `dev.elide.truffledata.truffle.TruffleData`
and wrap each row when passing it to a guest. In 0.33.0, pass the row
directly as in the [tagged example](https://github.com/elide-dev/truffledata/tree/v0.33.0/samples/grpc).

For a JavaScript function
`check` in a context assigned to a serialized executor, register a unary method
as follows.

```java
var handlers = RpcHandlers.builder(health, executor)
    .unary("Check", (call, request) ->
        RpcReply.snapshot(call.method().response(), check.execute(TruffleData.guest(request))))
    .build();
serverBuilder.addService(GrpcServices.bind(handlers, HealthGrpc.getServiceDescriptor()));
```

Use `GrpcServices.bind(handlers)` for plan-only registration. The generated
descriptor overload checks service, method and cardinality, then rebuilds each
selected method with `MethodDescriptor.toBuilder`. Use the same schema source for
both inputs. Arbitrary grpc-java marshallers cannot establish message schema
equivalence. Omitted methods are unimplemented. Interceptors see byte arrays.
This binding creates a service definition and leaves existing generated
`BindableService` implementations alone.

For server streaming, supply `serverStreaming("Watch", (call, request) -> source)`.
The source implements `RpcHandlers.Replies`. Each `next()` returns one owned
response row or null at end. The adapter checks transport readiness before
pulling, validates the response plan, and closes an opened source on termination.
See [HealthRows](../samples/grpc/HealthRows.java) for a guest generator.
For client streaming, `clientStreaming(name, call -> collector)` creates a
fresh `RpcHandlers.Collector` for each call. The adapter delivers ordered rows
to `onMessage` and calls `finish()` once on normal half-close, even for an
empty input stream. Return a single response row.

For bidirectional streaming, `bidirectional(name, (call, wakeup) -> duplex)`
creates a per-call `RpcHandlers.Duplex`. Its `next()` can return null while idle.
Signal `wakeup.run()` when more output or input capacity is available.
`acceptsInput()` controls demand. Use `onHalfClose()` to finish input and
`complete(inputEnded)` to distinguish idle from finished after draining replies.
Keep guest access confined to the executor. Release per-call state in `close()`.
See [StreamingRows](../samples/grpc/StreamingRows.java) for both patterns.

### Scheduling and limits

* The default limit is 256 admitted calls per service definition. Pass a positive
  third argument to `bind` to change it. Size this for the context and memory
  budget. Set the server's inbound message cap too. The adapter bounds reads
  using the method plan. Streaming requests receive one message credit at a time.
* The adapter propagates grpc-java Context onto the executor. Authenticate
  and select trusted metadata in interceptors. The host controls access to
  guest functions and enforces execution limits. Check `call.cancelled().getAsBoolean()`
  during long work. Cancellation cannot interrupt an arbitrary guest function.
* Keep the executor available for all admitted calls through cancellation and
  cleanup. Use a serial executor per single-threaded context. Stop and drain
  the server before closing the executor and then the context.
* Invalid protobuf maps to `INVALID_ARGUMENT`. Overflow and rejected admission
  map to `RESOURCE_EXHAUSTED`. A host handler may throw a grpc-java
  `StatusRuntimeException` to select a public status. Other runtime failures
  close with `INTERNAL`. Do not put sensitive diagnostics in public statuses.

## Use an embedder-owned HTTP/2 stack

For HTTP/2 streams delivered directly by the host, construct
`new GrpcHttp2(frames, maxCallsPerService, handlers)` once. Check the request
method, media type, identity encoding, authentication and deadline before
calling `open(path, transport)`. An unknown path finishes with UNIMPLEMENTED and
returns null. The [Bemo driver example](../samples/grpc/bemo/BemoHttp2.java)
runs on loopback and omits authentication.

* Implement `Transport.execute` as an ordered queue on the stream owner.
  Never run the submitted work inline.
* Feed `Stream.data` while `wantsInput()` is true. Keep any unconsumed bytes
  alive and resume at the advanced position on `Transport.read()`. Release
  each input lease after consumption or reset. Deliver `end()` after all DATA.
* Send each `write` envelope in order and signal `written()` on write credit.
  Send `grpc-status` in trailing HEADERS on `finish`, including success.
  On disconnect, expiry or write failure call `reset()` and retire the stream.

For a lower-level integration, grpc-java handles framing itself. Use the
following API only when your own
transport supplies gRPC envelopes. For already deframed bytes, use the request
and response plans directly.

1. Look up the canonical HTTP/2 path with `handlers.lookup(path)`. A null
   result means unimplemented. Enforce authentication, deadlines, admission
   and stream cardinality before dispatch.
2. Feed DATA chunks to the Rust [Decoder](../grpc/native/src/lib.rs), or use
   `frames.payloadSize(prefix, limit)` to size a contiguous reservation.
   Identity encoding is supported. Reject compression before guest execution.
3. For a complete envelope, call `frames.decode(binding.method().request(), frame)`.
   For the Rust decoder's payload alone, use `request().decode(buffer)`.
   Both produce owned rows. Release the immutable input lease before scheduling.
4. On `handlers.executor()`, call `binding.open(request, cancelled)` for one
   request or `binding.start(cancelled, wakeup)` for streaming input. Pull
   one reply per output credit. Close the source on that same executor at
   completion, expiry or reset. Keep guest values on the owning context.
5. Call `frames.encode(binding.method().response(), reply, output)` for a prefixed
   message. Submit only the returned slice. If Rust writes the prefix, use
   `response().encodeInto` instead. Discard the reservation on failure. Release
   it only when the transport relinquishes it, including after cancellation.

The host owns HTTP/2, flow control, status trailers and resets. The native
helpers handle the five-byte prefix. Protobuf decoding materializes owned
values. No zero-copy or performance claim is implied.

### Loading and linking

The adapter JAR uses the repository's Native Image initialization policy for
`dev.elide.truffledata`. Put application code in its own namespace. Construct
contexts, event loops, library arenas and service registrations at run time.
Generated binding metadata keeps native address initialization at run time.

On the JVM pass the absolute shared-library path and a live arena to
`GrpcFrames.load(path, arena)`. Grant native access to the loading module.
Use a shared arena for multiple threads. On Native Image, name the matching
archive `libtruffledata_grpc.a`, supply its directory via `-H:CLibraryPath`
and call `GrpcFrames.linked()` at run time. Both paths check the Myna
fingerprint. The Maven attachments use the [standard classifiers](PUBLISHING.md)
and include a generated C header. The prefix helpers never retain pointers.

## Reproduce the checks

```sh
bazelisk test --config=local //samples/grpc:test //grpc/native:test \
  //tools/release:grpc_consumer //tools/release:grpc_native_test
cargo test --locked --manifest-path grpc/native/Cargo.toml
samples/grpc/bemo/run.sh jvm
samples/grpc/bemo/run.sh native
```

The sample requires Maven, Bazelisk and OpenSSL with `-addext`. It creates
a temporary loopback certificate for Bemo 0.8.0's HTTP/2 listener. Each run checks
all four RPC shapes twice, first with grpc-java over Bemo sockets, then over
Bemo's native HTTP/2 driver with the TruffleData framing library. The generated
client uses shaded Netty and the JDK TLS provider. The JVM loads both shared
libraries via FFM. Native Image links both static archives. Bemo is a sample
dependency only. Transport protocol qualification stays upstream.

### Stage a local pair

```sh
bazelisk build --config=local //tools/release:grpc //tools/release:grpc-bindings \
  //tools/release:protobuf-runtime //tools/release:core //tools/release:bom
version=$(awk '/build_setting_default =/ {print $3; exit}' tools/release/BUILD.bazel | tr -d '"')
python3 tools/release/grpc_crate.py "$version-SNAPSHOT" build/grpc-dist
```

Use the version from the local Maven build when staging the crate. The script
packages from an isolated source copy and runs the packaged tests offline.
Extract the archive and use a Cargo path dependency on the extracted directory.
The Java publication layout is under `bazel-bin/tools/release/<module>/dev/elide/`.
The C entry points accept a pointer and byte count for a prefix window. A
successful `td_grpc_v1_inspect` returns the unsigned payload size as a signed
64-bit value. Negative results indicate short input (−1), compression (−2),
an exceeded limit (−3) or an invalid flag (−4). `td_grpc_v1_prefix` writes
five bytes and returns zero, or −1 for insufficient storage.
