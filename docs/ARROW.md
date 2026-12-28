# Apache Arrow IPC

> [!IMPORTANT]
> **Experimental.** TruffleData reads and writes a complete, little-endian Arrow IPC
> V5 **stream with one uncompressed record batch**. The supported column types
> are signed Int64, Float64, Bool, Utf8 and Binary. Each supports nulls.

The Rust codec checks framing, FlatBuffers metadata, column ranges, null counts,
variable-width offsets and UTF-8 before exposing any values. Java reads directly
from the checked column buffers. Primitive reads require no per-cell native calls.
Apache Arrow Java is a test and benchmark dependency only.
The [design notes](superpowers/plans/2026-12-28-arrow.md) cover the alternative
implementations and how the dependencies fit Elide.

## Install

Use the same version for the Arrow library, generated bindings and native
classifier. The library brings in core and the bindings transitively. With
Java 25 and Gradle, this example resolves the Linux x86-64 shared library.

```groovy
def td = '0.32.0'
repositories {
    maven { url = 'https://maven.elide.dev' }
    maven { url = 'https://maven.elide.dev/gvm-elide/25.7.0-elide.16' }
    mavenCentral()
}
configurations { arrowNative }
dependencies {
    implementation platform("dev.elide:truffledata-bom:${td}")
    implementation 'dev.elide:truffledata-arrow'
    arrowNative("dev.elide:truffledata-arrow:${td}:linux-x86_64@so") { transitive = false }
}
tasks.named('run', JavaExec) {
    jvmArgs '--enable-native-access=ALL-UNNAMED'
    doFirst { args configurations.arrowNative.singleFile.absolutePath }
}
```

With Maven, use `dev.elide:truffledata-arrow` and resolve the same artifact
with an explicit version, classifier and type for the native file. Use
`linux-aarch64@so` on Linux Arm64 or `macos-aarch64@dylib` on Apple silicon.
For Native Image, put the matching static archive in the image builder's
`-H:CLibraryPath` as `libtruffledata_arrow.a`. See the
[native platform table](PUBLISHING.md#prebuilt-natives) for linkage options.

Add `//arrow` and `//core` to the Java target. For a Native Image consumer, add
`//arrow/native:truffledata_arrow` to the image's `cc_deps` and construct
`new Arrow(new SvmArrow())` at run time. The [native acceptance target](../arrow/tests/BUILD.bazel)
shows the complete link configuration.

## Read and write a batch

This example runs with either backend. The validity byte `0b101` marks rows
zero and two as valid and row one as null.

```java
import dev.elide.truffledata.Batch;
import dev.elide.truffledata.DataNull;
import dev.elide.truffledata.Limits;
import dev.elide.truffledata.arrow.Arrow;
import dev.elide.truffledata.arrow.ArrowBatch;
import dev.elide.truffledata.arrow.ArrowColumn;

static Batch roundTrip(Arrow codec) {
  byte[] stream = codec.encode(
      ArrowColumn.longs("id", new long[] {10, 20, 30}),
      ArrowColumn.doubles("score", new double[] {1.5, 0, 2.5}, new byte[] {0b101}),
      ArrowColumn.booleans("active", new boolean[] {true, false, true}),
      ArrowColumn.strings("name", new String[] {"Ada", null, "林"}),
      ArrowColumn.binary("payload", new byte[][] {{-1}, {}, null}));

  try (ArrowBatch batch = codec.borrow(stream)) {
    assert batch.size() == 3;
    assert batch.column(0).getLong(2) == 30;
    assert batch.column(1).isNull(1);
    assert batch.row(1).read(1) == DataNull.INSTANCE;
    assert batch.column(4).getBinary(0).get(0) == 255;
    return batch.snapshot(Limits.DEFAULT);
  }
}
```

For a JVM consumer, build `//arrow/native:shared` and pass
`--enable-native-access=ALL-UNNAMED` on the class path. Supply the path to
the resulting `.so` or `.dylib` as `args[0]` in the following example.

```java
import dev.elide.truffledata.arrow.FfmArrow;
import java.lang.foreign.Arena;
import java.nio.file.Path;

try (var arena = Arena.ofConfined()) {
  var codec = new Arrow(new FfmArrow(Path.of(args[0]), arena));
  Batch owned = roundTrip(codec);
}
```

Both backends verify the Myna ABI fingerprint on construction. Use bindings
and libraries from the same revision. The repository's native build targets
cover Linux x86-64, Linux Arm64 and macOS Arm64. Intel macOS has no configured
Native Image build or qualification target here.

## Columns and guests

| Arrow field | Java source | Typed column read | Guest value |
| --- | --- | --- | --- |
| Signed Int64 | `ArrowColumn.longs` | `getLong(i)` | Signed 64-bit integer |
| Float64 | `ArrowColumn.doubles` | `getDouble(i)` | Double |
| Bool | `ArrowColumn.booleans` | `getBoolean(i)` | Boolean |
| Utf8 | `ArrowColumn.strings` | `getString(i)` | String |
| Binary | `ArrowColumn.binary` | `getBinary(i)` | Array of unsigned bytes |

All columns must have the same row count. Primitive columns are required by
default. For nullable primitives, pass a third argument with exactly
`(rows + 7) / 8` validity bytes, least significant bit first. Text and binary
columns accept null elements by default. Pass `false` as the third argument
to require every element. Text and field names must contain valid Unicode.

Guests see a batch as an array of rows. Each row supports zero-based field
ordinals and unique member names. Duplicate labels remain accessible by
ordinal. A null field is present. Generic `row.read(ordinal)` and
`column.get(i)` return `DataNull.INSTANCE` for nulls. Check `isNull(i)`
before typed reads of nullable columns. A typed getter throws
`ContractViolation` on a null or mismatched kind. `column.length(i)` counts
UTF-16 code units for text and bytes for binary.

## Truffle access

Myna handles batch decode and encode. Once the batch is open, `ArrowRow`
exports `DataLibrary` and caches typed accessors by schema and ordinal.
Guest interop exposes the batch as an array, rows as members and indexed
values, and binary data as unsigned bytes. Field reads check the batch
lease and access the validated Java array directly. This path requires no
Myna Truffle Cells runtime or per-field native calls. String materialization
runs behind a Truffle boundary.

The [compiled access test](../arrow/tests/Acceptance.java) exercises
`ReadLongNode`, `ReadDoubleNode`, `ReadBooleanNode` and `ReadLengthNode`
together. A separate loop exercises guest array access through a batch,
row and binary value. See the [allocation results](../benchmarks/results/arrow-prefix-20261228/README.md#verification).

The [guest test](../arrow/tests/ArrowGuests.java) runs JavaScript and Python
with Java host access disabled. It checks all five types, nulls, field names,
ordinals and retained views after batch close.

## Ownership and reuse

Create one `Arrow` per thread. It reuses scratch storage and the latest schema
layout. Keep the JVM library arena open through the last codec call. Decoded
batches hold Java storage and can outlive the arena and later codec calls.

* `codec.decode(bytes)` makes a defensive copy. The source can be reused when
  the call returns.
* `codec.borrow(bytes)` retains the original array. **Keep every alias immutable
  from entry until batch close**, including when re-encoding a batch. On Native
  Image the native call borrows the arrays only during the call. JVM FFM uses
  temporary native copies.
* Read and close each batch on its creating thread. Closing drops the backing
  array and invalidates value reads through retained rows, columns and binary
  views. Those reads and wrong-thread access throw `IllegalStateException`.
* `batch.snapshot(limits)` creates an independent core `Batch`. The core limits
  apply separately, including binary elements in the cell budget and UTF-16
  string bytes. For just one binary value, `getBinary(i).snapshot()` copies its
  bytes into an owned `DataArray`.

`codec.encode(batch)` reuses validated column locations from the immutable
input and serializes a fresh stream. The writer normalizes offsets, clears
hidden null payloads and padding, and emits an end marker. The resulting
bytes can differ from the input. `codec.encode(batch, out)` writes to a
caller-owned array distinct from the input.

For repeated writes from typed columns, reuse both a workspace and an output
array. The column factories retain their source arrays. Keep them stable during
each sizing and encoding call. Recheck workspace size after changing the data.

```java
ArrowColumn[] columns = {ArrowColumn.longs("id", new long[] {1, 2, 3})};
byte[] work = new byte[codec.workspaceSize(columns)];
byte[] out = new byte[4096];
int used = codec.encode(work, out, columns);
if (used > out.length) {
  out = new byte[used];
  used = codec.encode(work, out, columns);
}
// Consume only out[0..used).
```

Both output-buffer overloads return the required length and leave undersized
output untouched. A short workspace is an error. Keep the workspace, output
and source arrays disjoint. The workspace may contain raw values from null
slots and earlier calls. Keep it private.

## Wire limits

The reader expects a schema message followed by one record batch, including
a possible zero-row batch. It accepts the eight-byte IPC end marker or clean
EOF immediately after the batch. It requires modern continuation prefixes,
eight-byte alignment, named fields and ordered, non-overlapping buffers.

| Limit | Maximum |
| --- | ---: |
| Input, workspace and output, each | 256 MiB |
| Rows | 16,777,216 |
| Columns | 256 |
| UTF-8 bytes per field name | 65,535 |

Malformed input, exceeded limits and unsupported features raise
`IllegalArgumentException`. The supported [IPC stream profile](https://arrow.apache.org/docs/format/Columnar.html#ipc-streaming-format)
excludes IPC files and Feather, multiple batches, compression, dictionaries,
nested fields, large offsets, custom metadata and schema feature flags.
The API takes a complete byte array. Account for temporary buffers and any
retained batches or snapshots when budgeting process memory.

## Embed with Cargo

A Rust host can use the [truffledata-arrow rlib](../arrow/native/Cargo.toml)
from the same checkout as the Java classes. Adjust the path for the host
manifest.

```toml
[dependencies]
truffledata-arrow = { path = "../truffledata/arrow/native" }
```

The host owns the allocator and panic policy. Retain `td_arrow_fingerprint`,
`td_arrow_decode` and `td_arrow_encode` in the final link. Omit the standalone
native library when the host already supplies these exports. Cargo uses the
checked-in Myna bindings for the target ABI. See the
[host link check](../tests/cargo-link/lib.rs) and [binding comparison](../tests/cargo-link/check-bindings.sh).

Rust's `decode` writes a little-endian directory of offsets into the original
slice. Pass exactly its returned prefix to the encoder. For new data use
`encode` (ABI `retained_batch = 0`). Only use `encode_batch` (ABI
`retained_batch = 1`) with the unchanged input and directory produced by a
successful decode. This path checks ranges and ordering again and reuses the
UTF-8 validation from decode. Both writers build new schema and record batch
messages, clear padding and null payloads and terminate the stream.

The codec uses `simdutf8` for contiguous non-ASCII text, with NEON on Arm64
and runtime selection of AVX2, SSE4.2 or the fallback on x86-64. It verifies
individual string boundaries and handles arbitrary bytes in null slots.
ASCII and binary use a reduction over adjacent offsets. Release builds need
no host-specific CPU flags.

For repeated multilingual labels, the validator can check one complete UTF-8
prefix and compare every nonempty value byte for byte against it. Every suffix
must be ASCII and all offsets must stay ordered and in bounds. A mismatch
returns to the general UTF-8 and null checks. Projection never skips validation.

When materializing strings, a batch can retain one decoded prefix for labels
between 128 and 4,096 bytes. A byte comparison guards each reuse. Large text
columns with mixed UTF-8 widths can also reuse up to 4,096 UTF-16 code units
of scratch storage. Returned strings own their contents. Closing the batch
drops both the prefix and the scratch buffer.

## Verify

Run the following commands sequentially from the repository root on a
configured local build host.

```sh
bazelisk build --config=local //arrow //arrow/native:shared
bazelisk test --config=local //arrow/native:test //arrow/native:kernel_test \
  //arrow/tests:jvm //arrow/tests:guests //arrow/tests:oracle
bazelisk test --config=local //arrow/tests:jit //arrow/tests:native_test \
  //benchmarks/comparison/arrow:native_smoke
cargo test --locked -p truffledata-arrow
```

The [JVM oracle](../arrow/tests/ArrowOracle.java) checks both writer and reader
directions against Apache Arrow Java 20.0.0, including raw floating-point bits,
bitmap boundaries, UTF-8 and unsigned binary values. Both compiled tests
exercise typed reads and guest access. The Native Image test also checks
the static link and enforces the allocation budget.
See [fuzzing and sanitizers](FUZZING.md) for the Rust replay and cargo-fuzz
commands and the [Native Image comparison](../benchmarks/comparison/arrow/README.md)
for paired timing and peak RSS methodology.
The [Apple Silicon comparison](../benchmarks/results/arrow-prefix-20261228/README.md)
includes both Arrow Java validation modes, a varied multilingual control and
paired changes from the [initial measurements](../benchmarks/results/arrow-macos-arm64-20261228/README.md).
The [continuous workloads](BENCHMARKS.md#arrow-ipc-simulation) check the same four
input shapes under CodSpeed.

For an independent C++ oracle use a Python environment with PyArrow 27.0.0.
The optional test generates 85 streams with slices, duplicate labels, empty
arrays, different null densities and boundary sizes. It checks both Rust
writers agree, then checks the result with PyArrow's full batch validation.

```sh
cargo build --locked -p truffledata-arrow --example roundtrip
python3 arrow/tests/pyarrow_oracle.py target/debug/examples/roundtrip
```

## Generated schema sources

[The generated Rust tables](../arrow/native/src/gen/) are verbatim from
[Apache arrow-ipc 60.3.0](https://crates.io/crates/arrow-ipc/60.3.0), with
its LICENSE and NOTICE. The IPC reader and writer are TruffleData code.
Cargo and Bazel compile the checked-in tables against the FlatBuffers runtime.
To check the vendored files from the repository root, run the following in a
shell with `shasum` and `curl`.

```sh
(
  set -eu
  tmp=$(mktemp -d)
  trap 'rm -rf "$tmp"' EXIT
  curl -fsSL https://static.crates.io/crates/arrow-ipc/arrow-ipc-60.3.0.crate -o "$tmp/ipc.crate"
  echo "2a7217218ea4024f263eda3a276ec53a752ee3a9ba5f99014ff1c42f4bd77568  $tmp/ipc.crate" | shasum -a 256 -c -
  tar -xzf "$tmp/ipc.crate" -C "$tmp"
  src="$tmp/arrow-ipc-60.3.0"
  for file in "$src"/src/gen/*.rs "$src"/LICENSE.txt "$src"/NOTICE.txt; do
    cmp "$file" "arrow/native/src/gen/${file##*/}"
  done
)
```
