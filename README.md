![TruffleData — Schema-aware data access for GraalVM Truffle](docs/images/truffledata-banner.svg)

[![CI](https://github.com/elide-dev/truffledata/actions/workflows/ci.yml/badge.svg)](https://github.com/elide-dev/truffledata/actions/workflows/ci.yml)
[![Codecov](https://codecov.io/gh/elide-dev/truffledata/graph/badge.svg)](https://app.codecov.io/gh/elide-dev/truffledata)
[![CodSpeed](https://img.shields.io/endpoint?url=https://codspeed.io/badge.json%3Frepository%3Delide-dev/truffledata)](https://codspeed.io/elide-dev/truffledata)
[![Release](https://img.shields.io/github/v/release/elide-dev/truffledata)](https://github.com/elide-dev/truffledata/releases)
[![Java 25](https://img.shields.io/badge/Java-25-blue)](https://www.graalvm.org/)

**Bring data contracts into compiled guest code.** TruffleData gives Java and Elide
embedders schema-aware access to database results, protobuf messages, objects, and
sequences through GraalVM Truffle. Known types, presence, nullity, numeric widths,
and length constraints inform validation and specialized access.

[Get started](#choose-an-artifact) · [Architecture](#architecture) ·
[Contracts and samples](docs/CONTRACTS.md) · [Performance](#performance) ·
[Native Buffa integration](docs/BUFFA.md) · [Bebop (experimental)](docs/BEBOP.md) ·
[Arrow IPC (experimental)](docs/ARROW.md) ·
[rkyv, Cap’n Proto and build-time plans](docs/STATIC_PLANS.md)

```java
Schema result = Schema.of(Field.requiredLong("a"));
try (JdbcCursor rows = JdbcSource.execute(
    connection, "SELECT a FROM t WHERE a > ?", List.of(100L), result, Limits.DEFAULT)) {
  Batch batch;
  while ((batch = rows.nextBatch()) != null) {
    consume(batch); // Immutable rows can outlive the cursor.
  }
}
```

Adapters supply contracts, optionally informed by a known query or protobuf schema.
Ingestion validates the data; Truffle specializes reads. The database executes and
plans SQL. TruffleData neither parses SQL nor translates guest callbacks into queries.

## Architecture

```mermaid
flowchart LR
    JDBC["JDBC results"] --> Adapt["Adapters + contracts"]
    Proto["Protobuf messages / binary / text"] --> Adapt
    Json["JSON text (simdjson)"] --> Adapt
    Toml["TOML 1.1 (toml_edit)"] --> Adapt
    Csv["CSV text (strict RFC 4180)"] --> Adapt
    Arrow["Arrow IPC (experimental)"] --> Adapt
    Cbor["CBOR records (experimental)"] --> Adapt
    Bebop["Bebop binary (experimental)"] --> Adapt
    Objects["Objects + sequences"] --> Adapt
    Schema["Build-time or runtime schema"] --> Adapt
    Adapt --> Owned["Immutable batches, document snapshots and static rows"]
    Adapt --> Borrowed["Scoped Arrow, Buffa and JSON views"]
    Adapt --> Dynamic["Live dynamic records"]
    Owned --> Access["Interop / DataLibrary / generated getters"]
    Borrowed --> Access
    Dynamic --> Access
    Access --> Guest["Truffle guest execution"]
    Guest -. "Partial evaluation" .-> Code["Compiled specialized reads"]
```

Owned rows retain validated facts. Live objects validate mutable values, and borrowed
views enforce ownership, thread confinement, and lifetime. Java null stays at annotated
ingestion boundaries; present null and missing fields have distinct representations.

Use the JVM or Native Image. The optional Myna/Buffa backend supports JVM FFM and
static SVM linkage, with Java fallback. The JSON and YAML backends support
the same linkage through native parsers; YAML also offers a pure-Java kernel.
CSV runs on both runtimes in pure Java, with an optional native structural-index
kernel. Native attachments ship prebuilt for three platforms:

| Platform | Static archive | Shared library | LTO |
| --- | --- | --- | --- |
| Linux x86-64 (`linux-x86_64`) | `.a`, fat objects | `.so` | ThinLTO with clang/lld from the same archive |
| Linux AArch64 (`linux-aarch64`) | `.a`, fat objects | `.so` | ThinLTO with clang/lld from the same archive |
| macOS AArch64 (`macos-aarch64`) | `.a`, machine code | `.dylib` (`@rpath`) | ThinLTO with ld64.lld from `-bitcode.a` |

See [representation and compilation guarantees](docs/TRUFFLE.md),
[ownership and native setup](docs/BUFFA.md), the [JSON backend](docs/JSON.md),
[YAML backend](docs/YAML.md), [CSV backend](docs/CSV.md), and [TOML backend](docs/TOML.md).

The [TOML 1.1 adapter](docs/TOML.md) parses with Rust’s `toml_edit`
and exposes immutable Truffle tables and arrays, source locations and typed date/time
values. It also writes TOML from Java maps.

The experimental [Arrow IPC adapter](docs/ARROW.md) reads and writes one
uncompressed record batch per stream. A Rust codec validates the stream.
Truffle guests can read rows by name or ordinal, and Java callers can read
typed columns directly. [Native Image comparison with Arrow Java](benchmarks/results/arrow-prefix-20261228/README.md)

Maven and Gradle consumers can use the experimental rkyv and Cap’n Proto reader jars. rkyv
exposes primitive vector roots and projected struct fields as borrowed Truffle arrays.
Cap’n Proto uses generated schema readers over bounded segments. Build-time plan holders
are available for both formats, Protobuf, JSON, YAML, CSV and Bebop. The experimental
KDL 2 reader (`truffledata-kdl`) projects repeated nodes into owned rows using runtime or build-time plans. [Static plans and usage](docs/STATIC_PLANS.md)

> [!WARNING]
> **Bebop support is experimental.** `truffledata-bebop` encodes and decodes
> [Bebop](https://github.com/6over3/bebop-next) values in the 2026 indexed wire layout, with a
> strict profile that accepts one encoding per value and in-place reads for guests. It tracks an
> upstream alpha (`2026.0.0-alpha.6`), its strict profile is not frozen, and its API, wire
> identities and fixtures can change in any release. The static-plan benchmark measures the Java validator. Read the
> [Bebop backend](docs/BEBOP.md) before depending on it.

## Choose an artifact

Every artifact is in the `dev.elide` group, for example `dev.elide:truffledata-core`.

| Artifact | Purpose |
| --- | --- |
| `truffledata-core` | Schemas, batches, records and sequences |
| `truffledata-truffle` | Guest interop, Truffle exports and language integration for records, tapes and protobuf |
| `truffledata-jdbc` | Driver-independent JDBC ingestion and query contracts |
| `truffledata-jdbc-sqlite` | Native SQLite integration |
| `truffledata-jdbc-mysql` | MySQL Connector/J integration |
| `truffledata-jdbc-postgresql` | pgJDBC integration |
| `truffledata-grpc`, `truffledata-grpc-bindings` | Experimental [grpc-java server adapter](docs/GRPC.md) and native message framing |
| `truffledata-http` | Experimental [HTTP/1 heads and HTTP/2 frame prefixes](http/), JVM FFM and static Native Image |
| `truffledata-protobuf-runtime` | Stock-free protobuf plans, slab codecs, generated records and [ProtoJSON](docs/CONTRACTS.md#descriptor-free-text-input) via `truffledata-json` |
| `truffledata-protobuf` | Protobuf host compatibility, runtime schema compilation and contract generation |
| `truffledata-protobuf-buffa` | Native slab decoding, projections and reusable borrowed sessions |
| `truffledata-protobuf-buffa-bindings` | Myna bindings, pulled in by the Buffa adapter |
| `truffledata-protobuf-buffa-cells` | Opt-in: Buffa slab decoding through Myna Truffle cells (`-Dtruffledata.buffa.cells=true`) |
| `truffledata-cells` | Myna's Truffle cells runtime, pulled in by the opt-in `*-cells` routes |
| `truffledata-tape` | Shared values, sinks, snapshots and typed records for JSON, YAML and TOML, with the Myna value ABI |
| `truffledata-tape-jvm` | JVM FFM tape reader, pulled in by the JSON JVM backend; keep it off native-image classpaths |
| `truffledata-kotlinx` | Experimental [Kotlin serialization JSON format](docs/ADAPTERS.md#kotlin) for generated serializers |
| `truffledata-jackson` | Experimental [Jackson 2 parser factory](docs/ADAPTERS.md#jackson-2) for strings and UTF-8 bytes |
| `truffledata-snakeyaml` | Experimental [SnakeYAML-style load and dump](docs/ADAPTERS.md#snakeyaml-style-plain-data) for YAML 1.2 plain data |
| `truffledata-json` | [Java JSON codec](docs/JSON.md#streaming-json-and-protojson), native simdjson sessions, messages, streams, typed plans and the static SVM backend |
| `truffledata-json-jvm` | JVM FFM backend for JSON; keep it off native-image classpaths |
| `truffledata-json-bindings` | Myna JSON bindings, pulled in by the JSON adapter |
| `truffledata-json-cells` | Opt-in: the JSON document decode through Myna Truffle cells (`-Dtruffledata.json.cells=true`) |
| `truffledata-yaml` | YAML sessions, documents, streams, metadata and typed plans (no native code) |
| `truffledata-yaml-native` | Static SVM YAML backend; add it to native images that link the YAML archive |
| `truffledata-yaml-jvm` | YAML JVM FFM backend; keep it off native-image classpaths |
| `truffledata-yaml-bindings` | Generated native YAML bindings |
| `truffledata-yaml-java` | Pure-Java YAML kernel (no native library) behind the same sessions |
| `truffledata-yaml-snakeyaml` | SnakeYAML Engine event source for the Java YAML kernel |
| `truffledata-yaml-cells` | Opt-in: the native YAML decode path through Myna Truffle cells (`-Dtruffledata.yaml.cells=true`) |
| `truffledata-csv` | Strict streaming CSV into immutable string and primitive column batches, typed plans and one-pass export; pure Java |
| `truffledata-csv-native` | Optional native CSV kernel and static SVM backend |
| `truffledata-csv-jvm` | CSV JVM FFM provider; keep it off native-image classpaths |
| `truffledata-csv-cells` | Opt-in: the native CSV kernel through Myna Truffle cells (`-Dtruffledata.csv.cells=true`) |
| `truffledata-csv-bindings` | Generated native CSV bindings |
| `truffledata-bebop` | **Experimental.** Bebop encoding and decoding (general and strict profiles), `bebopc` descriptor loading, in-place rows, arrays and column views; pure Java |
| `truffledata-cbor` | **Experimental.** [CBOR](docs/CBOR.md) encoding, decoding and schema-bound records for JVM and Native Image |
| `truffledata-arrow` | **Experimental.** [Arrow IPC](docs/ARROW.md) stream reader and writer, borrowed batches, typed columns and prebuilt natives |
| `truffledata-arrow-bindings` | Generated Myna bindings pulled in by the Arrow adapter |
| `truffledata-kdl` | **Experimental.** KDL 2 node paths, positional arguments and named properties projected into owned rows |
| `truffledata-capnp` | **Experimental.** Unpacked Cap’n Proto frames through your generated Java schema readers |
| `truffledata-rkyv` | **Experimental.** Borrowed rkyv vectors and struct projections, with JVM and static Native Image backends and prebuilt natives |
| `truffledata-rkyv-bindings` | Generated native bindings, pulled in by the rkyv reader |
| `truffledata-toml` | [TOML 1.1](docs/TOML.md) reader and data writer, with JVM and static Native Image backends |
| `truffledata-toml-bindings` | Generated Myna bindings pulled in by the TOML reader |
| `truffledata-bom` | Aligned libraries, drivers and runtime dependencies |

Development builds use **Java 25** and **Elide GraalVM `25.7.0-elide.16`**. The example below uses the 1.0.0 BOM and its matching GraalVM repository.
Libraries are thin JARs; choose the adapters and guest runtimes your application needs.
Driver-specific artifacts bring their upstream drivers transitively.

```kotlin
repositories {
    mavenCentral()
    maven("https://maven.elide.dev")
    maven("https://maven.elide.dev/gvm-elide/25.7.0-elide.16")
}
dependencies {
    implementation(platform("dev.elide:truffledata-bom:1.0.0"))
    implementation("dev.elide:truffledata-core")
    implementation("dev.elide:truffledata-protobuf")
    // Add JDBC integrations or protobuf-buffa as needed.
}
```

[Release 1.0.0](https://github.com/elide-dev/truffledata/releases/tag/v1.0.0) includes
source/Javadoc JARs, consumer POMs, Gradle metadata, signatures, checksums, and
Arrow, Buffa, gRPC, HTTP, JSON, YAML, CSV, rkyv and TOML native attachments. See
[publishing and consumption](docs/PUBLISHING.md) for Maven, Bazel and native linking.

Release **0.31.0** adds [CBOR](docs/CBOR.md) encoding and decoding for Java
values and schema-bound records. The experimental module is pure Java.
Its tests exercise both wire directions with kotlinx.serialization.

Release **0.30.0** lets [Rust hosts build the TOML parser](docs/TOML.md#embed-with-cargo)
with their own allocator, including on Windows x64 and Linux x64 musl. The opt-in CSV,
YAML and Buffa cells use Myna 0.30.0 to check and borrow byte-array ranges for native
calls. The cells flags remain off by default. Myna changed the ABI fingerprints,
so upgrade the Java bindings and native libraries together.

Release **0.28.1** updates the opt-in Truffle cells runtime to Myna 0.28.1 for
parent cleanup, buffer coercion and unsigned argument fixes. Each Javadoc JAR now
includes [Elide Doclet](https://github.com/elide-dev/doclet) HTML and Markdown
pages, `llms.txt` and a versioned `api.json` model.

Release **0.28.0** fixes protobuf compatibility, Cap’n Proto frame rejection, CSV headers,
Bebop integer bounds and tape borrowing. The [experimental Rust YAML parser](yaml/native/README.md#pure-rust-parser-backend-opt-in-evaluation)
is available through Bazel. Published libraries continue to use rapidyaml.

Release **0.27.0** adds [typed nested RPC views](docs/RPC.md), prepared JSON member
paths, lazy typed guest access, [exact decimal reads](docs/JSON.md#read-exact-decimals)
and compact UTF-8 output. The [Native Image report](benchmarks/results/perf-0.27.0/README.md)
separates payload handling, guest reads, validation and serialization.

Release **0.23.0** uses GraalVM 25.6.0-elide.10, Myna 0.25.0 and Elide toolchain 2026.12.2. [Dependency changes](docs/RELEASE_0_23_0.md).

Release **0.21.0** packages the KDL 2 reader for Maven and Gradle. [KDL usage](docs/STATIC_PLANS.md#kdl) · [0.21.0 notes](docs/RELEASE_0_21_0.md).

Release **0.20.0** packages the Cap’n Proto and rkyv readers for Maven and Gradle. [Reader setup](docs/STATIC_PLANS.md#reader-jars) · [0.20.0 notes](docs/RELEASE_0_20_0.md).

Release **0.19.0** adds build-time plans for seven formats, including a JSON Schema generator
for simdjson and experimental rkyv and Cap’n Proto readers available as Bazel targets. The
README benchmarks compare runtime and build-time plans on the same inputs.
[0.19.0 notes](docs/RELEASE_0_19_0.md).

Release **0.18.0** regenerates the bindings with Myna 0.23.0 and moves the native libraries to
Elide toolchain 2026.11.8. The generated ABI fingerprints change for every seam, so upgrade the BOM,
bindings and native attachments together. GraalVM stays on `25.5.5-elide.33`. See the
[0.18.0 notes](docs/RELEASE_0_18_0.md).

Release **0.17.0** regenerates the bindings with Myna 0.22.0. The generated ABI fingerprints
change for every seam, so upgrade the BOM, bindings and native attachments together. GraalVM stays
on `25.5.5-elide.33` and the native toolchain on 2026.11.7. See the [0.17.0 notes](docs/RELEASE_0_17_0.md).

Release **0.16.0** moves the JVM and Native Image builds and the BOM to Elide GraalVM
`25.5.5-elide.33`; update the GraalVM repository URL with the BOM. The native libraries stay on
Elide toolchain 2026.11.7 and Myna 0.20.0. See the [0.16.0 notes](docs/RELEASE_0_16_0.md).

Release **0.15.0** updates the native libraries to Elide toolchain 2026.11.7 and the bindings
to Myna 0.20.0. Buffa and the experimental Bebop validator compile Myna’s implementation
checks against the generated Rust records. The shared cells runtime accepts host `BigInteger`
arguments for integer coercion. See the [0.15.0 notes](docs/RELEASE_0_15_0.md).

Release **0.14.0** moves the bindings to Myna 0.19.0: each seam now declares its status codes, flags,
limits and code tables once, as generated constants shared by C++, Rust and Java, with typed struct and
handle pointers and counted views. It also adds trufflecheck's Truffle and Native Image rules to the
build and fixes a borrowed-payload use-after-free on the JVM and six other bugs. See the
[0.14.0 notes](docs/RELEASE_0_14_0.md).

Release **0.13.1** is a fixes-only release: YAML (a rapidyaml undefined-behaviour fuzz finding, handler
exceptions, keep-chomped scalars), CSV mapped rows, JDBC `BIT` columns and an unbalanced tape `end()`.
See the [0.13.1 notes](docs/RELEASE_0_13_1.md).

Release **0.13.0** adds experimental [Bebop](docs/BEBOP.md) support as `truffledata-bebop`:
encoding and decoding in the 2026 indexed wire layout, a strict profile, a `bebopc` descriptor
loader and in-place reads. The other libraries and their natives are built from the same sources
as 0.12.0. See the [0.13.0 notes](docs/RELEASE_0_13_0.md).

Release **0.12.0** moves to Myna 0.18.0 and adopts its ownership model (borrows, resources,
status-reporting creates, held borrows) in the opt-in Myna Truffle cells of Buffa, JSON, YAML and
CSV; default routes are unchanged. Native attachments and bindings must be upgraded together (new
ABI fingerprints). See the [0.12.0 notes](docs/RELEASE_0_12_0.md).

Release **0.11.0** lands the SVM performance tranche: protobuf full slab decode
in about 0.52× stock protobuf-java's time, faster CSV typed/string readback, opt-in lazy `CsvText`
cells, faster JSON snapshot ingest, an opt-in Buffa Myna-cells artifact, and
correctness fixes across CSV, tape, Buffa, JSON and YAML. Maven Central remains
deferred under [#28](https://github.com/elide-dev/truffledata/issues/28). See the
[0.11.0 notes](docs/RELEASE_0_11_0.md).

Release **0.10.0** added native YAML APIs, compact JSON readers and streaming,
protobuf slab ownership and projections, allocation-free unknown-field queries,
CSV input windows/channel mapping, and native CSV SDKs with musl builds. Artifacts
are dual MIT/Apache-2.0 licensed and published on Elide Maven and GitHub. Maven
Central publication is deferred after an organization quota rejection; see [#28](https://github.com/elide-dev/truffledata/issues/28).
See the [0.10.0 notes](docs/RELEASE_0_10_0.md).

Release **0.9.0** added prebuilt natives for Linux x86-64, Linux AArch64 and macOS
AArch64, with static and shared libraries, Linux FatLTO objects and a separate
macOS ThinLTO archive. It uses Myna 0.13.0 and GraalVM 25.5.5-elide.27. See the
[0.9.0 notes](docs/RELEASE_0_9_0.md).

Release **0.8.0** added native JSON (simdjson, scoped guest values, typed plans,
sessions and streams), CSV (Commons CSV scope with SIMD structural-index kernels)
and a shared tape layer, on Myna 0.11.0 and Elide toolchain 2026.11.5. See the
[0.8.0 notes](docs/RELEASE_0_8_0.md).

Release **0.7.0** added opt-in native-index typed views and cached shared primitive
access, with stronger compilation, lifetime and coverage checks. Native **ABI 8**
requires matching bindings and native libraries. The new
[shared-consumer measurements](benchmarks/results/shared-consumer/README.md)
show lower Java allocation for native views, but full native ingestion remains
1.86× stock latency in that fixture. Native memory is accounted for separately;
these results do not establish an overall performance win.

## Performance

The [0.27.0 protobuf and JSON comparisons](benchmarks/results/perf-0.27.0/README.md)
cover borrowed and owned messages, direct RPC buffers, multilingual text, exact
numbers, fragmented streams and compact output. The cards below show the earlier
November 30 build-time plan comparison.

The four cards compare engines on the same original fixtures. **Build-time plan** marks a plan prepared in the Native Image and reused during measurement. All suites ran in sequence on one pinned Linux amd64 CPU. Each bar is the median of fresh process medians. Whiskers show the range across those processes.

- **JSON.** On the mixed documents, compiled reads took **33.2 ns** through the tape reader, **266.3 ns** with the runtime typed plan and **264.8 ns** with the build-time plan. On the three-field records, decode and read took **205.7 ns** with the reused runtime plan and **204.8 ns** with the reused build-time plan.
- **Protobuf.** Decode and release of the full message took **1,307 ns** through the generated runtime plan and **1,021 ns** through the build-time plan. Both allocated **1,608 Java bytes/message**. Retained compiled reads had overlapping process ranges.
- **CSV and YAML.** The runtime and build-time plans had overlapping throughput ranges on both CSV sizes and both YAML shapes. The two YAML plans each allocated **144 Java bytes/record** on block input.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/bench-plans-20261130/json-dark.svg">
  <img alt="JSON on Native Image: runtime and build-time plans alongside the generic reader, fastjson2, DSL-JSON, jsoniter, Jackson and Gson" src="docs/images/bench-plans-20261130/json-light.svg">
</picture>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/bench-plans-20261130/protobuf-dark.svg">
  <img alt="Protobuf on Native Image: generated messages with runtime or build-time plans, slab, session and protobuf-java" src="docs/images/bench-plans-20261130/protobuf-light.svg">
</picture>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/bench-plans-20261130/csv-dark.svg">
  <img alt="CSV on Native Image: runtime and build-time typed plans, native index scan, FastCSV and Jackson CSV" src="docs/images/bench-plans-20261130/csv-light.svg">
</picture>

<details>
<summary>YAML: TruffleData APIs compared</summary>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/bench-plans-20261130/yaml-dark.svg">
  <img alt="YAML on Native Image: runtime and build-time plans, tape, trees and snapshots on identical records" src="docs/images/bench-plans-20261130/yaml-light.svg">
</picture>

</details>

Java heap figures exclude native storage. The JSON number-heavy case uses nested coordinate arrays, outside the current typed plan schema. CSV’s string panels measure all-string materialization. [Every plotted value](docs/images/bench-plans-20261130/cards.md) · [Raw measurements and reproduction](benchmarks/results/bench-plans-20261130/README.md) · [Image and source hashes](docs/images/bench-plans-20261130/manifest.json) · [Historical 0.12.0 capture](docs/COMPARISON_BENCHMARKS.md#release-0120-benchmark-cards)

<details>
<summary>0.10.0 paired SVM charts</summary>

The **0.10.0** charts use the completed November 8 paired SVM runs: three fresh
processes per image/cell, Linux x86-64, O2, serial GC, and no PGO. The baseline is
`9a1dcec`; each format's candidate was measured in its own preserved image.
These are workload-specific results, not a new timing capture of the combined release.
They predate final release fixes and packaging; exact measured sources and images
are recorded with the charts.

- Nested/repeated typed JSON ingest takes **9.5–15.5% less time**. Generic JSON
  ingest is **2.2% slower**; its compiled reads remain faster than the measured tree libraries.
- Protobuf full slab reads take **16.2% less interpreter time / 32.1% less peak time**,
  while direct stock getters remain faster and some cold reads regress.
- CSV retained-string construction improves **1.5–2.0% in aggregate time**.
  Retained batches and reference consumers have different ownership contracts.

![Generic JSON: ingestion, compiled reads, and Java allocation on the same fixture](docs/images/svm-tranche-20261108/comparison-json-generic.svg)

![Protobuf: warm reads versus direct stock and guest interop, with cold-read tradeoffs](docs/images/svm-tranche-20261108/comparison-protobuf.svg)

<details>
<summary>Typed JSON, CSV, and protobuf decode controls</summary>

![Typed JSON ingest gains and the flat/generic control regressions](docs/images/svm-tranche-20261108/comparison-json-typed.svg)

![CSV string fixture changes and retained-batch versus reference-consumer throughput](docs/images/svm-tranche-20261108/comparison-csv.svg)

![Protobuf decode, resident consumption, and Java allocation with ownership differences](docs/images/svm-tranche-20261108/comparison-protobuf-controls.svg)

</details>

Whiskers retain every fork's range; they are not confidence intervals. Java heap
figures exclude native storage. See the [current report and raw evidence](benchmarks/results/svm-tranche-20261108/README.md),
[chart methodology and regeneration](docs/COMPARISON_BENCHMARKS.md#release-0100-paired-svm-charts),
and [source/image/artifact hashes](docs/images/svm-tranche-20261108/comparison-manifest.json).

</details>

<details>
<summary>Historical 0.3.0–0.5.0 measurements</summary>

The comparison suite measures **AOT, interpreter, peak guest JIT, and Java heap
allocation** on SVM. It compares our generic and generated access APIs with protobuf
Java, plus MySQL/Postgres INT4 decoder functions. All engines share one native executable.

![Generated getters: interpreter reads against stock protobuf](docs/images/generated-access/comparison-generated-interpreter.svg)

![Generated getters: peak JIT reads against stock protobuf](docs/images/generated-access/comparison-generated-peak.svg)

![Generated getters: ingestion Java heap allocation](docs/images/generated-access/comparison-generated-allocations.svg)

<details>
<summary>Generic API comparisons, including MySQL and PostgreSQL</summary>

![Generic interpreter reads](docs/images/generated-access/comparison-interpreter.svg)

![Generic peak JIT reads](docs/images/generated-access/comparison-peak.svg)

![Generic ingestion allocations](docs/images/generated-access/comparison-allocations.svg)

</details>

Measured implementation **`c8ef96a`**, included in **0.4.0**, on Elide GraalVM
`25.5.5-elide.24`. The 88-cell run uses three fresh timing processes and three separate
allocation processes per cell. Bars show medians; whiskers show minimum/maximum process
medians, not confidence intervals. Lower is better.

- Buffa nested interpreted reads: **51.79 → 22.58 ns/row** with generated getters.
- Owned generated scalar ingestion: **29.82 ns / 56 bytes**, versus stock **67.01 ns / 136 bytes**.
- Buffa scalar ingestion: **232 Java heap bytes** through the generic API, **200** through generated getters; the 0.3.0 generic baseline used **320**.
- Primitive-only SQL fixture ingestion: **128 bytes**, down from **160**.

Stock remains faster in several binary paths. General nested Buffa messages still
materialize rows and arrays. Java heap counts exclude native memory and compiler threads;
SQL cases measure decoder functions, not servers or complete queries. Buffa binary input
starts in unmanaged memory, and stock nested guest reads cross an explicit Truffle boundary.
Large owned-byte ingestion was noisy. See the [full results and methodology](docs/COMPARISON_BENCHMARKS.md),
[raw measurements](benchmarks/results/svm-comparison-c8ef96a/comparison.json), and
[measurement run](https://github.com/elide-dev/truffledata/actions/runs/41776420028).
Earlier runs remain available; these are workload-specific measurements, not performance guarantees.

### In development: independent protobuf runtime

Development code separates the descriptor-free runtime from the optional protobuf-java
bridge, adds a bounded descriptor-set compiler, and generates concrete scalar records,
builders and codecs. Buffa scalar decoding uses fixed native results without allocating
an index, and typed messages own their lifetimes directly.

Release **0.5.0** adopts **Myna 0.8.0**, adds native SIMD Unicode support,
and enforces detachment before scoped rows enter owned containers. Measured allocation
improvements are **128 → 80 bytes** for static-row fixtures and **104 → 24 bytes** for
compact scalar serialization (stock: **56 bytes**).

In the latest repeat, generated scalar parse/project at peak measures **24.9 ns versus
stock’s 115.1 ns**; Buffa Timestamp ProtoJSON measures **1.18 µs versus 10.26 µs**.
Generated nested full ingestion is **3.40 µs versus 2.12 µs**, and serialization is
**1.55 µs versus 1.19 µs**. Generic nested decoding remains behind at **14.54 µs**.
Shared-runner timings vary substantially between runs; both reports and their ranges
are retained. These changes ship in **0.5.0**. These shared-runner measurements predate the latest
[dedicated-host profiles and paired optimization results](docs/COMPARISON_BENCHMARKS.md#reusing-the-native-buffa-index); they are not new release measurements.

<details>
<summary>Development measurements and remaining gaps</summary>

![Current development parse/project peak](docs/images/independent-latest/comparison-projection-peak.svg)
![Current development binary serialization](docs/images/independent-latest/comparison-serialization.svg)

See the [current 120-cell run and caveats](docs/COMPARISON_BENCHMARKS.md#current-generated-graph-comparison)
and the [independent runtime API and limits](docs/CONTRACTS.md#independent-protobuf-runtime-unreleased).
Concrete generated binary decoders and serializers cover nested/repeated schemas when every
reachable message has at most 64 fields. Editions, extensions and MessageSet remain unsupported.

</details>

</details>

## Protobuf and generated access

[RPC contracts](docs/RPC.md) bind protobuf services once from descriptors or
generated JVM plans. Generate TypeScript and Python declarations alongside Java
and validate guest replies directly against the response schema.

The experimental [grpc-java adapter](docs/GRPC.md) binds all four RPC
shapes to row handlers. The [samples](samples/grpc/) call JavaScript handlers
through grpc-java and through an embedder-owned Bemo HTTP/2 driver.
The release also includes a [Rust framing crate](grpc/native/).

The [HTTP library](http/) ships as a JAR with prebuilt native libraries
and a [Rust crate](http/native/). Clients and servers can parse HTTP/1
request and response heads and peek at HTTP/2 frame prefixes.
See the [paired Native Image measurements](benchmarks/results/http-heads-20261228/).

The [embedder example](samples/grpc/#embedding-with-native-buffers) uses
`ProtoPlan.decode(ByteBuffer)` and `encodeInto` with native buffers and hands
an owned request to a JavaScript guest after releasing the input.

Provide schemas at build time with the Bazel/protoc contract generator, or compile
descriptors at runtime. Sources accept `MessageOrBuilder`, binary protobuf, ProtoJSON,
and protobuf text format; schemaless wire inspection is also available.

Generated `Access_` classes bind to a `ProtoPlan` and expose primitive getters, presence
checks, and array/bytes lengths for both owned and borrowed rows. Keep the accessor in
a final guest-node field so partial evaluation can fold its plan and field ordinals.
Reads retain contract and lifetime checks. See [generated getters](docs/CONTRACTS.md#generated-protobuf-getters)
and [executable integration samples](docs/CONTRACTS.md).

## Embedding JDBC

```java
Schema result = Schema.of(Field.requiredLong("a"));
try (JdbcCursor cursor = JdbcSource.execute(
    connection, "SELECT a FROM t WHERE a > ?", List.of(100L), result, Limits.DEFAULT)) {
  Batch batch;
  while ((batch = cursor.nextBatch()) != null) {
    Batch.Row row = batch.row(0);
    // Retained rows stay valid after advancing or closing the cursor.
  }
}
```

The supplied connection remains owned by the caller. The cursor owns its prepared statement and result set. SQL parameters use JDBC binding. A null contract requests conservative JDBC metadata inference. Explicit contracts bind by ordinal, so aliases and duplicate database labels are supported without reparsing SQL. Duplicate labels require ordinal access.

The extended overload accepts a `Decoder` and `StatementConfigurer`. These are the driver-cooperation points for Elide: configure fetch behavior, implement exact conversions, or supply a result-specific schema. PostgreSQL cursor fetching and MySQL streaming have driver/transaction requirements; the adapter never changes transaction policy on a borrowed connection. Local batching does not bound a driver's internal buffering.

Ingestion validates every contract. There is no unchecked “trusted” escape hatch. A null, missing field, unsupported value, or incompatible numeric conversion fails rather than manufacturing a default. Cursors are single-pass and thread-confined; batch and iterator consumption cannot be mixed. Closing a cursor releases pending rows, but already returned rows remain usable.

## Guest access

Elide can put a row or cursor into a guest binding without enabling Java host access. Rows implement member and ordinal access; JDBC cursors implement iterable/iterator messages and an explicit `close()` operation.

```js
for (const row of rows) {
  consume(row.a);
}
// Close explicitly when stopping early.
rows.close();
```

```python
for row in rows:
    consume(row.a)
```

The internal `DataLibrary` is for cooperating implementations. `ReadLongNode` provides a primitive read with a bounded schema/ordinal cache. It belongs beneath an adopted Truffle root or parent node; it is not a host-side replacement for the public interop API.

## Representations and semantics

| Representation | Ownership and specialization |
| --- | --- |
| `Batch` | Immutable snapshots; primitive INT64 columns, independent null/missing state |
| `StaticLayout` | Language-owned immutable records; final narrow integer, floating point and boolean properties |
| `DynamicRecord` | Live `DynamicObject` view; cached shape-aware access and validation of mutable values |
| `ProtoPlan` / `ProtoRow` | Lossless protobuf contracts, separate presence, compact scalars and generated access |
| Buffa `TypedRow` | Scoped borrowed typed views; inline small integer records and borrowed bytes |
| `JsonMessage` / `TapeSnapshot` | Scoped native JSON index or its immutable heap copy; ordered members, exact number tokens |
| `CsvBatch` / `CsvRow` | Immutable, unconfined CSV batches over retained input; string spans unescaped on read, primitive INT64/FLOAT64/BOOLEAN columns |
| `DataArray` | Sequences without a column schema |

`DataNull` is the interop null object; `Missing` is an internal presence marker.
Missing fields raise the appropriate interop access error. `ExactNumber` preserves
unsigned 64-bit integers and exact decimal values without silently rounding.

LOBs, vendor-specific JDBC values, dates/times and arbitrary host objects require
explicit adapter policies. Unsupported objects are rejected. RPC execution remains
extension work; protobuf text/JSON parsing is supported, and general JSON
([JSON backend](docs/JSON.md)) and CSV ([CSV backend](docs/CSV.md)) are in development.

## Build and verify

Bazelisk selects the pinned Bazel version. **Bazel is the only build system.**
Builds default to BuildBuddy Linux amd64 remote execution and caching, with pinned
JDKs, native toolchains and executor images. Keep credentials outside source control.

```sh
bazel build //core:core //jdbc:jdbc //protobuf:protobuf
bazel test //...
bazel test //tests:compiled --nocache_test_results
```

Gazelle generates source membership; dependency boundaries remain explicit. See
[Bazel setup](docs/BAZEL.md) for configuration, local execution and target generation.

Reusable CI workflows use pinned actions and runner hardening. They check:

- JSpecify/NullAway nullness, compiler warnings and positive/negative compiler probes.
- Contracts, presence, numeric precision, lifetimes, budgets, shape mutation and cache fallback.
- GraalJS/GraalPy interop, real MySQL/PostgreSQL servers, and native SQLite.
- JVM and SVM guest compilation, blocklist rejection controls, graph/AST budgets and allocation ceilings.
- Static native linking, Java fallback, publication consumers, Codecov coverage and JUnit reports.
- [66 CodSpeed simulation workloads](docs/BENCHMARKS.md), separate from the guest-JIT timing suite.

These gates exercise supported paths and enforce regression budgets. They do not certify
arbitrary downstream guest code or every deployment configuration. See [Truffle checks and scope](docs/TRUFFLE.md).

## Reference shelf

| Reference | What it covers |
| --- | --- |
| [Contracts and samples](docs/CONTRACTS.md) | Schemas, nullity, protobuf presence, generated access and integration examples |
| [Myna/Buffa](docs/BUFFA.md) | Native parsing, borrowed views, ownership, JVM and SVM setup |
| [JSON](docs/JSON.md) | simdjson backend, ownership, number policy, interop and embedder export |
| [YAML](docs/YAML.md) | Native YAML parsing, metadata, typed plans, sessions, streams and a schema-exact emitter |
| [CSV](docs/CSV.md) | Strict CSV contract, limits, typed plans, streaming, interop and export |
| [Truffle guarantees](docs/TRUFFLE.md) | Specialization, boundaries, compilation and allocation gates |
| [Untrusted-input testing](docs/FUZZING.md) | Fuzz harnesses, sanitizer profiles, corpus replay and coverage gaps |
| [Comparison benchmarks](docs/COMPARISON_BENCHMARKS.md) | Raw results, charts, caveats and reproduction |
| [Continuous benchmarks](docs/BENCHMARKS.md) | CodSpeed simulation cases and methodology |
| [Build](docs/BAZEL.md) / [Publishing](docs/PUBLISHING.md) | Bazel, BuildBuddy, Maven artifacts and release operations |
| [TruffleCEL](https://github.com/elide-dev/trufflecel) | CEL evaluation with native TruffleData integration |

## License

TruffleData is dual licensed under [MIT](LICENSE-MIT) or [Apache 2.0](LICENSE-APACHE), at your option (`MIT OR Apache-2.0`).
