# Java Object Serialization

Use Bazel target `//jvm` or the experimental `dev.elide:truffledata-jvm` jar.
The pure Java codec reads and writes one root in a
[Java Object Serialization stream](https://docs.oracle.com/en/java/javase/25/docs/specs/serialization/protocol.html).
An ordinary `ObjectOutputStream.writeObject` call produces this framing.
For read-only snapshots and guest access, see [graph snapshots](SERIALIZATION.md).

## Reading and editing data

```java
import dev.elide.truffledata.jvm.JvmSerialization;
import dev.elide.truffledata.jvm.JvmSerialization.Instance;

Object root = JvmSerialization.decode(bytes);
if (root instanceof Instance person && person.descriptor().name().equals("example.Person")) {
  var fields = person.fields().get("example.Person");
  if (fields.containsKey("name")) fields.put("name", "Ada");
}
byte[] edited = JvmSerialization.encode(root);
```

The decoded graph owns its values. Repeated handles refer to the same Java
object and cycles are preserved. Use identity when walking a graph. Each call
starts with a fresh handle table.

| Stream value | Representation |
| --- | --- |
| Null | `DataNull.INSTANCE`. Java null also writes null. |
| String | `String`, including short and long modified UTF-8 forms |
| Ordinary serializable object | `Instance` with mutable field maps indexed first by declaring class name, then by field name |
| Primitive or reference array | `ArrayValue` with mutable `elements()`, including nested arrays |
| Enum constant | `EnumValue` with a descriptor and a constant name |
| Class literal | `JvmSerialization.ClassValue` with a descriptor |

To build a graph, supply a `Descriptor` with the binary class name,
serial version UID, `Kind`, ordered `Field` list and serializable parent
descriptor (or null). An instance creates a map for every declaring class,
including classes with zero fields. Fill all fields before encoding. Allocate
objects and arrays before linking cyclic values.

Use field signatures such as `Ljava/lang/String;` or `[I`. Array class
names use dots, for example `[Ljava.lang.String;`. Primitive slots require
the corresponding boxed Java type, including `Character` for `C`. Use
primitive fields first and reference fields second, sorted by name within
each group. Share descriptor instances for shared descriptor handles.

## Embedding

The codec never resolves a stream name to a host class, constructs an instance
of a named class, or runs its serialization hooks. The default decode path
has no callbacks. An embedder can opt in to two independent no-op extension
methods on a per-call basis.

```java
var names = new java.util.ArrayList<String>();
var objects = new java.util.ArrayList<JvmSerialization.Instance>();
Object root = JvmSerialization.decode(bytes, new JvmSerialization.Embedder() {
  @Override public void resolveClass(JvmSerialization.Descriptor descriptor) {
    names.add(descriptor.name());
  }

  @Override public void onDeserialize(JvmSerialization.Instance value) {
    objects.add(value);
  }
});
```

Only after the whole stream passes structural validation does the codec
notify the embedder once per descriptor handle, then once per ordinary
instance handle. Each group follows wire handle order. The complete graph
is available during callbacks. Exceptions from callbacks propagate to the
caller. Keep any approved bindings in embedder-owned state. Treat names,
UIDs and fields as untrusted data. The codec cannot verify local class
compatibility or assignability. Re-encoding data preserves that trust
boundary. A receiver using Java's native deserialization mechanism may still
execute application code.

## Wire scope and limits

The codec supports default serializable field layouts, including inherited
and shadowed fields. It rejects custom `writeObject` layouts (including many
JDK collections), `Externalizable`, proxies, class annotations, standalone
descriptors, block data, resets, stream exceptions and additional roots.
Unsupported tags, malformed data and exhausted budgets raise
`ContractViolation`.

Pass a `JvmSerialization.Budget` to either direction to change the defaults
of 16 MiB, 262144 items and depth 64. Items include references, descriptor
entries, class slots, fields and array elements. The byte limit also bounds
the sum of reference-field signature lengths in UTF-16 code units,
including repeated signatures. Depth also limits the superclass chain.

## Interoperability tests

Run `bazel test //jvm/tests:jvm` for JDK interoperability, graph identity,
callback isolation, malformed streams and limits. The suite includes 512
generated valid graphs with seed `0x266aced`. It varies object links, shared
and equal-but-distinct strings, UTF-16 code units and byte arrays. It checks
the decoded fields and reference identities, compares the re-encoding to
the JDK's bytes with and without a descriptor plan, then reads and rewrites
that output with the JDK.
Additional cases check all 65,536 UTF-16 code units and row batches across the
compact handle table's capacity. The JDK reader runs only on locally generated,
trusted test fixtures.

## Reusing scratch space

For repeated work on one thread, create a session at run time from a
[generated or manually compiled plan](STATIC_PLANS.md#jvm-and-v8-serialization).

```java
var codec = Rows.PLAN.newSession();
Object first = codec.decode(firstBytes);
Object second = codec.decode(secondBytes);
byte[] output = codec.encode(first);
```

The immutable plan can be shared between workers. Each session belongs to
its creating thread. It holds 1,024 UTF-16 code units of scratch space and
128 reference slots. It clears used slots after each call, including failures.
Larger inputs can use the ordinary codec. The caller owns every returned
byte array and graph. No closing step is required. Use the plan directly
for one-off calls or for decoding with embedder notifications.

A session trades some string throughput for lower allocation. See
[allocation and peak RSS measurements](../benchmarks/results/serialization-memory-20270101/README.md)
for the cost of that trade on Native Image and the JVM.

## Performance

For recurring descriptors, [generate a build-time plan](STATIC_PLANS.md#jvm-and-v8-serialization)
or reuse `JvmSerialization.Plan.compile(descriptors, budget)`. See the
[pre-session paired results](../benchmarks/results/serialization-kryo-20270101/README.md)
for both directions with the same streams and limits, and the
[initial plan results](../benchmarks/results/serialization-plans-20270101/README.md)
for the first descriptor-only implementation.

The [benchmark harness](../benchmarks/serialization/README.md) compares the same
wire format with SmallRye Serial and JDK streams. It also measures registered
Kryo and Fory with their own encodings. See the [original Native Image and JVM
results](../benchmarks/results/serialization-20270101/README.md) for payload
sizes, timings and allocations.

A plan can decode a flat object or a homogeneous object array with a small
per-call handle table. It checks the exact descriptor bytes, item and depth
costs and all references. The fast writer accepts unedited ordered slots.
Requesting the field maps, a different descriptor, or more complex sharing
can select ordinary traversal. The same budgets and wire rules apply.
String roots use a separate modified UTF-8 path with the same handling of
NULs, surrogate halves and the 65,535-byte short-string boundary.

A decoded byte array owns packed storage behind its mutable signed-byte list.
For a class with no serializable parent the decoder validates and decodes all
fields immediately. It builds editable maps on the first call to `fields()`
or during graph capture. Encoding includes edits in either case.
