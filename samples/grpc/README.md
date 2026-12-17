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

[HealthRows.java](HealthRows.java) compiles the request and response plans once
per server. Each generated method's `toBuilder` preserves the RPC name, cardinality
and schema metadata. The new service descriptor and both handler registrations
use the same rebuilt method instances. Only these two RPCs are implemented.

Netty caps each inbound message at 64 KiB (65,536 protobuf bytes). The request
marshaller also bounds its read to that limit plus one overflow byte. Oversize
requests return `RESOURCE_EXHAUSTED`. The adapter calls `requests.decode(bytes)`
inside the RPC so it can report malformed protobuf through `onError` as
`INVALID_ARGUMENT`. Throwing from the server parser can lose that status.

Both handlers take a `ProtoRow` and a `StreamObserver<ProtoRow>`. The decoded
request owns its data and every update is a separate immutable row. No callback
depends on the input stream staying open. Sending allocates an encoded byte array
with `responses.encode(row)`. Other transports can call the same plan methods
on protobuf payloads and supply their own framing and limits. All grpc-java
dependencies stay in the test-only sample.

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
sample instead decode the payload once and send rows through the response
marshaller.

## Embedding with native buffers

[EmbeddedHealth](EmbeddedHealth.java) uses only the protobuf runtime and core.
It accepts plans and a callback from the embedder. The integration test uses
the same generated Health descriptors as the grpc-java client and executes
`request => request.service === 'demo'` in JavaScript with host access disabled.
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

For static tooling, derive read-only TypeScript declarations and Python
protocols from the same descriptor set at build time. Match guest member
names, field presence, enum numbers and integer ranges to the actual interop
contract. The existing protoc plugin generates Java contracts and accessors.
TypeScript and Python declaration generation remains future work.
