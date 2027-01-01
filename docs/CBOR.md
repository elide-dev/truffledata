# CBOR for host serializers

Use Bazel target `//cbor` or the `dev.elide:truffledata-cbor` jar from a build
that includes this experimental module. The Java codec takes one complete
data item per call. It has no Kotlin or native dependency. Run
`bazel test //cbor/tests:jvm` for the wire and record tests.

## Binding constructor fields

Use `dev.elide.truffledata.cbor.CborPlan` for records encoded as maps.
Build the schema once in descriptor order. The field names are the serialized
names. A label map lets a field accept both a name and a numeric label and
selects the label when writing.

```java
var schema = Schema.of(
    Field.integer("id", 32, true, false, false),
    new Field("note", Field.Kind.STRING, true, true));
var plan = new CborPlan(schema, Map.of("id", 1L), true, Limits.DEFAULT);
byte[] wire = plan.encode(new Object[] {42, Missing.INSTANCE});
Batch.Row row = plan.decode(wire);
long id = row.accessor(0).readLong(row);
boolean useDefault = row.get(1) == Missing.INSTANCE;
```

The boolean enables ignoring unknown fields. The one-argument constructor
uses names and rejects unknown fields. Duplicate fields fail even if one
occurrence uses a name and the other a label. Pass `Missing.INSTANCE` to
omit an optional field and `DataNull.INSTANCE` for explicit null. The caller
chooses which defaults to omit and applies them when reading absent fields.

Records use the core value model. A byte string becomes `DataArray.copyOfBytes`
storage with unsigned elements. Other arrays become ordinary `DataArray`
values. Nested text-keyed maps become owned rows with inferred fields of
kind `ANY`. The root schema and core `Limits` apply on both paths. Typed
float fields with a 32-bit constraint write binary32. Use `ExactNumber` for
unsigned 64-bit fields. For tagged values, nested numeric labels or positional
records use the generic API.

## Binding arbitrary values

`Cbor.decode(bytes)` returns an independent Java tree. `Cbor.encode(value)`
writes indefinite arrays and maps in iteration order. To request definite
lengths use `Cbor.encode(value, true, Cbor.Budget.DEFAULT)`. Both forms read
back through the same decoder. Definite lengths alone do not imply canonical
ordering.

For an untagged tree with string map keys, use
`TruffleData.guest(DataGraph.snapshot(Cbor.decode(bytes)))` for read-only
[guest access](SERIALIZATION.md). This preserves byte strings as unsigned
sequences. The graph adapter does not interpret CBOR shared-reference tags.

| Wire value | Java value |
| --- | --- |
| Integer | `Long`, or `BigInteger` outside signed 64-bit range. The encoder also accepts boxed byte, short and int. |
| Half, single, double | `Float` for half and single, `Double` for double |
| Boolean, null | `Boolean`, `DataNull.INSTANCE`. Java null also writes null. |
| Text, byte string | `String`, `byte[]`. Indefinite chunks are joined on read. |
| Array, map | `List`, insertion-ordered `Map`. Use a list for positional records. |
| Semantic tag | `Cbor.Tagged(number, value)` with unsigned tag bits in a Java long. Nest tags around keys, values or whole objects. |

For the default kotlinx.serialization `ByteArray` representation, pass a list
of signed byte values. For example, `List.of(0, -1)` writes `9f 00 20 ff`.
For `@ByteString` or a format configured to use byte strings, pass
`new byte[] {0, -1}` to write `42 00 ff`. The JVM tests run against
kotlinx-serialization-cbor-jvm 1.9.0 in both directions for pairs, nullable
integer lists in maps, and byte arrays in both encodings.

The generic codec supports scalar map keys, optionally tagged, except for
byte strings. It rejects duplicate keys, undefined and other unsupported simple
values, malformed UTF-8, invalid breaks and trailing data. Native CBOR integers
range from −2⁶⁴ through 2⁶⁴−1. Tags are preserved without interpreting their
semantics. The default wire budget allows 16 MiB, 262144 items and depth 64.
Pass a `Cbor.Budget` to the generic methods to change those limits.
