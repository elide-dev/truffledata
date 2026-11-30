# Static plans for borrowed data

`static_plan_library` generates a Java holder with one typed `public static final PLAN` field. Its jar registers a generated Native Image Feature that initializes the holder and its schema types at image build time. The image builder constructs reachable plans once. The same jar initializes the holder on first use on the JVM. Create library bindings, mappings, buffers and readers at run time. The native consumer test uses the repository’s Truffle image setting, `--initialize-at-build-time=dev.elide.truffledata`. Application plan holders can live in their own package.

## JSON Schema

Pass a schema file to the generator and link `//json/native:svm` into the image. Property declaration order determines field ordinals. Property order in the input document is independent.

```starlark
static_plan_library(
    name = "event",
    java_package = "example.plans",
    class_name = "Event",
    format = "json",
    schema = "event.schema.json",
)
```

For example, this schema gives `id` ordinal zero.

```json
{"type":"object","additionalProperties":false,"required":["id"],"properties":{"id":{"type":"integer","minimum":0}}}
```

```java
try (var plan = Event.PLAN.bind()) {
  for (byte[] document : documents) {
    try (var row = plan.decode(document)) {
      consume(row.longValue(0));
    }
  }
}
```

Bazel translates the schema into Java descriptors. The generated Feature builds the typed layout into the image heap. Each worker binds its own native handle. Decoding uses the existing simdjson structural index and TruffleData typed slot writer. Returned records own their storage independently of the plan. On the JVM, pass an open `JsonJvm` decoder to `Event.PLAN.bind(decoder)`.

The generator accepts a typed subset of draft 2020-12. Every object must declare `additionalProperties: false`. It supports required and optional properties, nullable fields, booleans, strings with code-point length bounds, signed 64-bit integers with inclusive bounds, binary64 numbers, nested records, homogeneous arrays of non-null scalars or records, and acyclic local `$ref` references to simple names in `$defs`. Unsupported assertions in reachable schemas fail generation. The wire representation follows the typed JSON reader: integer fields require integer tokens (`1.0` is rejected), numbers must fit the destination type, and duplicate object keys are rejected. See the [object](https://json-schema.org/understanding-json-schema/reference/object) and [numeric](https://json-schema.org/understanding-json-schema/reference/numeric) JSON Schema specifications for the general semantics.

## rkyv

The repository target `//rkyv` reads rkyv 0.8 archives with aligned primitives, little-endian byte order and 32-bit relative pointers. Choose `BYTES` for `Vec<u8>`, `U32` for `Vec<u32>`, or `I64` for `Vec<i64>`. A plan can select a root vector or a vector field in an archived struct.

```starlark
load("//bazel:static_plan.bzl", "static_plan_library")

static_plan_library(
    name = "record_values",
    java_package = "example.plans",
    class_name = "RecordValues",
    format = "rkyv",
    schema = "U32",
    rust_root = "archive_schema::Record",
    rust_field = "values",
    rust_deps = [":archive_schema"],
)
```

The generator compiles against the producer's Rust type. It checks the archived field type and emits the enclosing archived struct's size, alignment and field offset. The field must be accessible from the generator crate. Use a portable layout with the same features on the generator host and all archive consumers. For a root vector, omit the three `rust_*` attributes.

In Native Image, add `//rkyv/native:truffledata_rkyv` to the image's `cc_deps`. A backend verifies the linked Myna ABI once at construction. A heap borrow pins the array only during projection. Inputs up to 64 KiB take the bounded leaf call. Larger inputs use a transitioning call. A mapped-file borrow reads directly from its confined mapping.

```java
var backend = new SvmRkyv();
try (var file = FileChannel.open(path);
     var mapped = backend.map(RecordValues.PLAN, file, 0, Math.toIntExact(file.size()))) {
  RkyvVector values = mapped.view();
  long first = values.get(0);
}
```

On the JVM, build `//rkyv/native:shared`, load it with `new FfmRkyv(libraryPath, libraryArena)`, and call `borrow(plan, nativeSegment)`. Myna derives the call length from the segment. The projected view inherits the input scope and can outlive the library binding. Keep the source immutable, including through writable aliases. Keep mapped files intact while open. Misaligned or malformed projections fail at open. Projection validates the selected vector and checks that its payload fits before the enclosing root. Sibling fields are outside that validation.

Both routes cross the seam once per projection. The Rust kernel uses upstream rkyv byte checking and returns an offset and length. Indexed reads and primitive reductions then use bounded loads on the original storage. The view exports a Truffle interop array. `bytes()` exposes a read-only segment and `snapshot()` returns an owned TruffleData array.

## Cap’n Proto

`//capnp` reads a complete unpacked stream frame using the reader factory emitted by `capnpc-java`. Construct `new CapnpPlan<>(MySchema.Event.factory)` or generate a holder with `format = "capnp"`, `schema = "example.MySchema.Event"`, and the generated Java schema target in `deps`.

```java
MySchema.Event.Reader event = EventPlan.PLAN.borrow(frame);
long id = event.getId();
```

The caller's buffer position, limit and byte order are preserved. Segment slices are read-only and bounded to each segment's extent. Fields use the generated schema getters, including defaults and cross-segment pointers. Traversal and nesting limits apply during reads. Pass `ReaderOptions` to the constructor to customize them. Each reader owns its traversal budget. Keep the underlying bytes immutable and accessible for its lifetime.

To expose fields to guest code, bind a `CapnpProjection` once. Its ordinal getter returns the guest representation declared by the TruffleData schema. This projection exposes a signed 64-bit ID.

```java
var projection = new CapnpProjection<>(
    EventPlan.PLAN, Schema.of(Field.requiredLong("id")), (event, ordinal) -> event.getId());
AbstractRow row = projection.borrow(frame);
```

## Protobuf

Use `proto_contract_library` to compile the proto sources. In `static_plan_library` set `format = "protobuf"`, `schema` to the generated contracts class, `message_name` to the fully qualified protobuf message name, and `deps` to the generated contracts target. The holder constructs a descriptor-free `ProtoPlan` with the generated decoder factories and a null language. Its structural limits are `Limits.DEFAULT`. Override `max_depth` and `max_wire_bytes` to set decoding budgets (defaults of 64 levels and 64 MiB).

The three schema examples and the JVM and SVM consumer checks are in [tests/staticplans](../tests/staticplans/BUILD.bazel).

[Paired Native Image timings and allocation measurements](../benchmarks/results/static-plans-20261130/README.md) cover sparse and dense rkyv reads and single-segment Cap’n Proto reads.

## YAML, CSV and Bebop

For YAML, use `format = "yaml"` with the same closed record schema file accepted by the JSON generator. The generated holder stores a YAML typed layout. Bind it with `MyYaml.PLAN.bind(session)`. The session supplies its backend, limits and YAML options. The returned plan outlives that session and must be closed. A native image using the static parser links `//yaml/native:svm` and includes `//yaml:svm`.

For CSV, use `format = "csv"` and set `schema` to the fully qualified name of a Java class with public static fields `Schema SCHEMA` and `CsvFormat FORMAT`. Put its library in `deps`. The holder compiles the reusable `CsvPlan` at image build time, including fixed header bindings where applicable. Use `MyCsv.PLAN.parse(bytes)` and close the batch.

For experimental Bebop, use `format = "bebop"`, set `message_name` to the named root definition and provide a Java class with public static fields `BebopSchema SCHEMA`, `BebopProfile PROFILE` and `BebopLimits LIMITS`. The holder compiles a `BebopCodec` from those descriptors. Use `MyBebop.PLAN.open(bytes).row()` for a struct root. This consumes the existing descriptor API. The benchmark uses the published Java validator.

## Correctness and fuzzing

The static-plan acceptance tests run the same 512 deterministic cases on the JVM and in Native Image. Each case checks rkyv element reads, guest interop, snapshots and reductions against source values, then checks rejection of an oversized vector. Cap’n Proto tests use the upstream writer, vary segmentation, byte order and buffer position, compare the complete payload and ID, and require rejection after truncation or extension. Separate cases cover the 512-segment boundary, wrong-thread and closed mapped-file access, and the Myna leaf threshold.

```sh
bazelisk test --config=local //rkyv/native:test //tests/staticplans:archive_fixture_test \
  //tests/staticplans:test //tests/staticplans:native_test
```

The rkyv Rust projection has a coverage-guided libFuzzer target. It checks accepted byte spans from arbitrary input and compares a generated struct-field projection with the values serialized by upstream rkyv. To run a bounded AddressSanitizer campaign with the repository’s pinned Rust toolchain and cargo-fuzz installed:

```sh
cd rkyv/native
corpus_dir=$(mktemp -d)
cargo fuzz run --target "$(rustc --print host-tuple)" --sanitizer address \
  projection "$corpus_dir" fuzz/seeds -- -runs=100000 -max_len=4096 -seed=1732
```

The local macOS arm64 campaign completed 100,000 inputs without a sanitizer or property failure. The Cap’n Proto coverage is structured generative testing of the TruffleData reader and framing contract. Long-running fuzz campaigns, Linux qualification and guest compiled-graph measurements remain open.
