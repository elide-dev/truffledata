# Graph snapshots and guest access

`DataGraph` in `truffledata-core` captures a read-only graph from plain Java
values. Use `truffledata-truffle` to expose that graph to guests. Neither
module depends on either serialization codec. Add the [JVM](JVM_SERIALIZATION.md) or
[V8](V8.md) codec only if you need to read or write that format.

## Capture a graph in Java

```java
import dev.elide.truffledata.DataGraph;
import java.util.LinkedHashMap;

var source = new LinkedHashMap<String, Object>();
source.put("id", 42L);
source.put("self", source);
DataGraph snapshot = DataGraph.snapshot(source);
var node = (DataGraph.Node) snapshot.root();
assert node.member("self") == node;
assert snapshot.nodes().get(node.id()) == node;
```

The root can also be a scalar. Maps with string keys, lists and byte arrays
become nodes. The snapshot copies each container once using reference
identity. Equal containers stay distinct. Node IDs are local to a snapshot.
Walk `nodes()` to visit each container once without following cycles.

A node exposes `memberNames()`, `member(name)`, `length()` and `element(index)`.
A length of −1 means there are no indexed elements. Java null on read means
an absent member, hole or invalid index. Explicit null and missing values use
`DataNull.INSTANCE` and `Missing.INSTANCE`. Java null on input becomes explicit
null. Use `DataGraph.Hole.INSTANCE` for an absent position in a dense list.

To expose another host type, implement `DataGraph.Source`. Describe its direct
edges once and let core traverse the graph. Only use the sink during the call.

```java
record Link(String label, Object next) implements DataGraph.Source {
  @Override public void describe(DataGraph.Sink sink) {
    sink.member("label", label);
    sink.member("next", next);
  }
}
```

A source can supply named members and either `sink.elements(list)` or
`sink.sparse(length)` with present indices supplied as decimal member names.
Sparse storage scales with present entries. The default budget is
`Limits.DEFAULT.maxCells()` (262144). The root, every member and every list
position count, including holes and repeated references. A byte array counts
as a single value. Control input bytes separately at the codec boundary.
For a larger graph pass `DataGraph.snapshot(source, maxCells)`.

Keep the source stable while copying. Later edits do not affect the snapshot.
Retain the original format-specific model for editing and re-encoding.

## Guest access

```java
import com.oracle.truffle.api.interop.InteropLibrary;
import dev.elide.truffledata.truffle.TruffleData;
import dev.elide.truffledata.truffle.TruffleGraph;

Object root = TruffleData.guest(snapshot);
Object id = InteropLibrary.getUncached().readMember(root, "id"); // 42L
```

`TruffleGraph.guest(source)` combines capture and projection. It also accepts
an existing snapshot. Each projection creates one guest wrapper per node and
shares the snapshot's storage. `TruffleData.unwrap` returns the core node for a
guest container.

Pass `V8.decode(bytes)` or `JvmSerialization.decode(bytes)` as the source for
a serialized graph. Java class names remain data. Graph projection never
loads classes named in a stream or invokes deserialization hooks. See
[JVM embedding](JVM_SERIALIZATION.md#embedding) for optional host callbacks.

| Decoded value | Guest access |
| --- | --- |
| JVM instance | `className`, `serialVersionUID`, `fields[declaringClassName][fieldName]` preserve shadowed fields |
| JVM class or enum | `className`, `serialVersionUID`, plus `name` for an enum constant |
| JVM array | Array elements plus `className` and `serialVersionUID`. Bytes are signed and chars are one-code-unit strings. |
| V8 object | Own properties as members, including names like `__proto__` as ordinary data |
| V8 array | Array elements and named properties. Sparse indices are also decimal member names. Holes are unreadable. |
| V8 Map or Set | Ordered `entries` with `key` and `value`, or ordered `values` |
| V8 ArrayBuffer or view | Unsigned bytes, or members `buffer`, `kind`, `byteOffset` and `byteLength` describing the view |
| V8 Date, RegExp or boxed value | `millis`, `source` and `flags`, or `value`, respectively |
| V8 BigInt | Core exact number, subject to the core integer conversion limit |
| Null or V8 undefined | Guest null or the distinct TruffleData missing sentinel |

Use the usual interop array and member messages. A sparse array can have a
large logical length, so enumerate its present members when possible.
Run `bazel test //jvm/tests:jvm //v8/tests:jvm //core/tests:graph //truffle/tests:graph`
for the wire and guest suites.
