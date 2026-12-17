# Protobuf RPC contracts

TruffleData 0.26.0 provides the message boundary for a service. A transport
supplies the method name and a deframed payload. The embedder owns guest
contexts, handler lookup, scheduling, deadlines, cancellation and flow control.
See the [grpc-java and native-buffer examples](../samples/grpc/) and
[Elide runtime integration](https://github.com/elide-dev/runtime/issues/3958).

## Bind once at registration

With `truffledata-protobuf-runtime`, load a serialized FileDescriptorSet
generated with `protoc --include_imports --descriptor_set_out=service.pb`.
The runtime reader requires no protobuf-java classes. It accepts the same
bounded proto2 and proto3 subset as `ProtoDescriptors.compile`.

```java
RpcPlan service = ProtoDescriptors.compileService(
    null, descriptorBytes, "truffledata.lossless.SampleRpc", Limits.DEFAULT, 16, 1 << 20);
RpcPlan.Method check = service.method("Check");
```

The final argument bounds both descriptor bytes and individual wire payloads.
Each method has a local name, request and response plans, and independent
`clientStreaming()` and `serverStreaming()` flags. For example,
`service.path("Check")` returns `/truffledata.lossless.SampleRpc/Check`.
The plans share a model. Keep that model with the service registration and
bound the number of registrations. A new binding has a distinct identity.

## Generate types at build time

The existing Bazel `proto_contract_library` emits Java by default. To generate
all three targets from the [test service](../tests/native_proto3.proto), run
these commands at the repository root with Java 25, Bazelisk and protoc.

```sh
bazelisk build --config=local //protobuf:protoc-gen-truffledata
mkdir -p build/rpc
protoc -I tests --plugin=protoc-gen-truffledata="$PWD/bazel-bin/protobuf/protoc-gen-truffledata" \
  --truffledata_out=class=Contracts,languages=java+typescript+python:build/rpc \
  tests/native_proto3.proto
```

The plugin also ships as the main class
`dev.elide.truffledata.protobuf.ContractPlugin` in `truffledata-protobuf`.
Use a launcher with that artifact and its runtime dependencies on the classpath.
Select any nonempty subset of the three languages. Compile generated Java
against `truffledata-protobuf-runtime`. The other two outputs are declarations
for editors and type checkers. Use type-only imports.

### JVM

```java
var model = Contracts.create(null, Limits.DEFAULT, 16, 1 << 20);
var service = Contracts.rpc_truffledata$lossless$SampleRpc(model);
var check = service.method("Check");
var access = new Contracts.Access_truffledata$lossless$Sample(check.request());
var view = new Contracts.View_truffledata$lossless$Sample(access, check.request().decode(input));
long count = view.get_count();
```

The generated service factory checks endpoint definitions and uses literal
contracts. Its `Service_` interface accepts typed views, with `Iterable` on
streaming sides. A view holds an accessor and a row. It inherits the row's
lifetime. Use `has_*` for protobuf presence, including explicit scalar defaults.

### TypeScript

```ts
import type { Service_truffledata__lossless__SampleRpc } from "./Contracts";

const handlers: Service_truffledata__lossless__SampleRpc = {
  rpc_Check: r => ({ count: r.count + 1 }),
  rpc_Watch: r => [{ text: r.text }],
  rpc_Collect: rows => ({ count: Array.from(rows).length }),
  rpc_Chat: rows => Array.from(rows, r => ({ text: r.text })),
};
```

### Python 3.11+

```python
from __future__ import annotations

from typing import TYPE_CHECKING

if TYPE_CHECKING:
    from Contracts import Reply_truffledata__lossless__Sample as Reply
    from Contracts import Row_truffledata__lossless__Sample as Sample


def rpc_Check(request: Sample) -> Reply:
    return {"count": request[0] + 1}
```

Save the handler beside `Contracts.pyi` as `build/rpc/handler.py`. With the
Python overlay installed on Elide 1.7.0-rc.1, check both files with
`elide ty check build/rpc` and `elide ruff check build/rpc`. With standalone
uv, use `uvx ty check build/rpc` and `uvx ruff check build/rpc`.

Python requests support typed ordinal reads. Use them when names shadow
sequence members such as `count`, or are Python keywords. Ordinals follow
declaration order, starting at zero. Guard absent message members with
`hasattr` or handle an unavailable index. Scalar reads expose protobuf defaults.
The generated Python service protocol uses the same `rpc_` prefix and
`Iterable` convention as Java and TypeScript. These signatures describe
synchronous handlers. Streaming orchestration stays with the embedder.

## Run a handler

```java
var request = check.request().decode(input);
var reply = check.dispatch(request,
    row -> RpcReply.snapshot(check.response(), guestFunction.execute(row)));
int written = check.response().encodeInto(reply, output);
```

Here `guestFunction` is a polyglot Value in the owning context. The host reads
JavaScript objects or Python dictionaries directly. Use original protobuf field
names, numeric enums, byte sequences of integers in 0–255 and sequences of
key/value entry records for maps. Use exact integers for 64-bit values.
Omit fields to request defaults. Unknown fields, nulls, multiple alternatives
of one oneof, duplicate map keys, missing required fields and budget overruns
fail validation. Accessors can execute guest code, so enforce execution limits
in the context. The resulting row owns its values and survives context closure.

`dispatch` checks plan identity and handles one synchronous request/reply pair.
It accepts a live Buffa session row. Keep the session and input leased during
the callback and never save a borrowed row in guest state. Use `snapshot()`
before queueing or retaining a request. A borrowed response is rejected.
Do not recycle the writable output window until the transport finishes sending.

CI measures service binding, direct decode, a Truffle identity call, typed field
reads and direct encode as separate fixed-work Native Image simulations. They
do not measure a network round trip, guest-language execution or throughput.
