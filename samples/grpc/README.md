# grpc-java Health with TruffleData rows

Run from the repository root with JDK 25 and Bazelisk.

```sh
bazelisk run --config=local //samples/grpc
bazelisk test --config=local //samples/grpc:test
```

The sample starts a plaintext Netty server on an ephemeral loopback port. A
generated `HealthGrpc` blocking stub checks the service named `demo` and watches
a simulated startup. The stream ends after two updates and the server shuts down.

```text
Check SERVING
Watch NOT_SERVING
Watch SERVING
```

[HealthRows.java](HealthRows.java) registers JavaScript handlers for Check and
Watch with the [reusable server adapter](../../docs/GRPC.md). It compiles the
service plan once and uses a serialized executor with host access disabled.
The server and request plan enforce a 64 KiB message limit. The tests cover
malformed input, cancellation, backpressure and native input lease release.

[StreamingRows.java](StreamingRows.java) adds Collect and Chat. The loopback
checks include an empty upload and two replies before client half-close.
To exercise all four shapes on grpc-java with Bemo sockets and on Bemo's
native HTTP/2 stack, install Maven and OpenSSL with `-addext` and run
`samples/grpc/bemo/run.sh jvm` or `samples/grpc/bemo/run.sh native`.
The latter builds a Native Image with Bemo and the gRPC framing crate statically linked.

## Keeping a generated server

An application extending `HealthGrpc.HealthImplBase` keeps generated Java types
on both sides of the callback. With the same precompiled request plan, take an
owned snapshot before passing data to row-based application code.

```java
@Override
public void check(HealthCheckRequest request, StreamObserver<HealthCheckResponse> out) {
  ProtoRow row = ProtoCompiler.snapshot(requests, request);
  ServingStatus status = lookupStatus(row);
  out.onNext(HealthCheckResponse.newBuilder().setStatus(status).build());
  out.onCompleted();
}
```

Here `lookupStatus` is application logic. grpc-java has already parsed the
generated request before this callback runs. The direct row handlers in the
sample instead decode the payload once and encode owned replies with the response plan.

## Embedding with native buffers

[EmbeddedHealth](EmbeddedHealth.java) uses only the protobuf runtime and core.
It accepts an RPC plan and a callback from the embedder. The integration test uses
the same generated Health descriptors as the grpc-java client and executes
`request => ({status: request.service === 'demo' ? 1 : 2})` in JavaScript with host access disabled.
It closes the native input arena before the guest runs and verifies the reply
with the stock protobuf parser.

1. Bind the RPC to request and response plans once per schema and context.
   Use generated plans for known schemas or compile descriptors at registration
   for dynamic services. Bound any cache of tenant-supplied schemas.
2. The transport validates the frame, enforces decompression limits and lends
   one contiguous payload, for example a direct buffer or a live
   `MemorySegment.asByteBuffer()` window. Keep it immutable while `receive`
   runs. Release the lease once decode returns. The row owns its field values.
3. Schedule the row on the owning context's executor. Guest member access uses
   Truffle interop. Language implementers can specialize `DataLibrary` reads
   against the plan. Neither path exposes a native address to guest code.
4. Reserve space and call `encodeInto` with a writable window. Use
   `encodedSize` for exact reservation if needed. That adds a sizing pass,
   since `encodeInto` checks capacity itself. Send only the written range.
   Hold the output lease through asynchronous send completion or cancellation.

The transport owns routing, deadlines, credits, cancellation, status mapping
and gRPC framing. A Rust transport can use the same contract. The sample
models a native lease with Java 25 arenas and does not ship a Rust server.
Decoding still materializes owned values and encoding can allocate temporary
objects. Neither operation retains the transport's buffer.

See [RPC contracts](../../docs/RPC.md) for service binding, JVM, TypeScript and
Python type generation and direct guest reply validation with `RpcReply.snapshot`.
