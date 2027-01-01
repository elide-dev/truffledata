<p align="center">
  <img src="docs/images/truffledata-banner.png" width="100%" alt="TruffleData, schema-aware data access: an ikat cloth on a wooden loom above a bay at blue hour">
</p>

<h1 align="center">TruffleData</h1>

<p align="center">
  <strong>Schema-aware data access for GraalVM Truffle.</strong><br>
  Database results, protobuf messages, objects and sequences for Java and Elide embedders.
</p>

<p align="center">
  <a href="https://github.com/elide-dev/truffledata/actions/workflows/ci.yml"><img src="https://github.com/elide-dev/truffledata/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <a href="https://app.codecov.io/gh/elide-dev/truffledata"><img src="https://codecov.io/gh/elide-dev/truffledata/graph/badge.svg" alt="Codecov"></a>
  <a href="https://codspeed.io/elide-dev/truffledata"><img src="https://img.shields.io/endpoint?url=https://codspeed.io/badge.json%3Frepository%3Delide-dev/truffledata" alt="CodSpeed"></a>
  <a href="https://github.com/elide-dev/truffledata/releases"><img src="https://img.shields.io/github/v/release/elide-dev/truffledata" alt="Release"></a>
  <a href="https://www.graalvm.org/"><img src="https://img.shields.io/badge/Java-25-blue" alt="Java 25"></a>
</p>

<p align="center">
  <a href="#choose-an-artifact">Get started</a> ·
  <a href="#performance">Performance</a> ·
  <a href="#architecture">Architecture</a> ·
  <a href="docs/CONTRACTS.md">Contracts and samples</a> ·
  <a href="#build-and-verify">Build and verify</a> ·
  <a href="#reference-shelf">Reference</a>
</p>

TruffleData brings data contracts into compiled guest code. Known types, presence,
nullity, numeric widths and length constraints inform validation and specialized access.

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

The database plans and executes the query. TruffleData checks incoming rows
against the schema, and Truffle specializes reads in guest code.
See [JDBC setup](#embedding-jdbc) and [JavaScript and Python examples](#guest-access).

## Choose an artifact

Use **Java 25** and **Elide GraalVM `25.7.0-elide.16`** with the TruffleData
1.2.0 BOM. The BOM aligns versions across modules. Add the adapters your
application needs. For example, the [JDBC sample](#embedding-jdbc) uses these
Gradle dependencies plus your database driver.

```kotlin
repositories {
    mavenCentral()
    maven("https://maven.elide.dev")
    maven("https://maven.elide.dev/gvm-elide/25.7.0-elide.16")
}
dependencies {
    implementation(platform("dev.elide:truffledata-bom:1.2.0"))
    implementation("dev.elide:truffledata-core")
    implementation("dev.elide:truffledata-jdbc")
}
```

[Release 1.2.0](https://github.com/elide-dev/truffledata/releases/tag/v1.2.0) includes
source/Javadoc JARs, consumer POMs, Gradle metadata, signatures, checksums, and
Arrow, Buffa, gRPC, HTTP, JSON, YAML, CSV, rkyv and TOML native attachments. See
[publishing and consumption](docs/PUBLISHING.md) for Maven, Bazel and native linking.

<details>
<summary>All Maven artifacts in the <code>dev.elide</code> group</summary>

Driver-specific JDBC artifacts pull in their upstream drivers transitively.

| Artifact | Purpose |
| --- | --- |
| `truffledata-core` | Schemas, batches, records, sequences and [graph snapshots](docs/SERIALIZATION.md) |
| `truffledata-truffle` | Guest interop, Truffle exports and language integration for records, graphs, tapes and protobuf |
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
| `truffledata-protobuf-buffa-cells` | Opt-in Buffa slab decoding through Myna Truffle cells (`-Dtruffledata.buffa.cells=true`) |
| `truffledata-cells` | Myna's Truffle cells runtime, pulled in by the opt-in `*-cells` routes |
| `truffledata-tape` | Shared values, sinks, snapshots and typed records for JSON, YAML and TOML, with the Myna value ABI |
| `truffledata-tape-jvm` | JVM FFM tape reader, pulled in by the JSON JVM backend. Keep it off native-image classpaths |
| `truffledata-kotlinx` | Experimental [Kotlin serialization JSON format](docs/ADAPTERS.md#kotlin) for generated serializers |
| `truffledata-jackson` | Experimental [Jackson 2 parser factory](docs/ADAPTERS.md#jackson-2) for strings and UTF-8 bytes |
| `truffledata-snakeyaml` | Experimental [SnakeYAML-style load and dump](docs/ADAPTERS.md#snakeyaml-style-plain-data) for YAML 1.2 plain data |
| `truffledata-json` | [Java JSON codec](docs/JSON.md#streaming-json-and-protojson), native simdjson sessions, messages, streams, typed plans and the static SVM backend |
| `truffledata-json-jvm` | JVM FFM backend for JSON. Keep it off native-image classpaths |
| `truffledata-json-bindings` | Myna JSON bindings, pulled in by the JSON adapter |
| `truffledata-json-cells` | Opt-in JSON document decode through Myna Truffle cells (`-Dtruffledata.json.cells=true`) |
| `truffledata-yaml` | YAML sessions, documents, streams, metadata and typed plans (no native code) |
| `truffledata-yaml-native` | Static SVM YAML backend. Add it to native images that link the YAML archive |
| `truffledata-yaml-jvm` | YAML JVM FFM backend. Keep it off native-image classpaths |
| `truffledata-yaml-bindings` | Generated native YAML bindings |
| `truffledata-yaml-java` | Pure-Java YAML kernel (no native library) behind the same sessions |
| `truffledata-yaml-snakeyaml` | SnakeYAML Engine event source for the Java YAML kernel |
| `truffledata-yaml-cells` | Opt-in native YAML decode path through Myna Truffle cells (`-Dtruffledata.yaml.cells=true`) |
| `truffledata-csv` | Strict streaming CSV into immutable string and primitive column batches, typed plans and one-pass export, in pure Java |
| `truffledata-csv-native` | Optional native CSV kernel and static SVM backend |
| `truffledata-csv-jvm` | CSV JVM FFM provider. Keep it off native-image classpaths |
| `truffledata-csv-cells` | Opt-in native CSV kernel through Myna Truffle cells (`-Dtruffledata.csv.cells=true`) |
| `truffledata-csv-bindings` | Generated native CSV bindings |
| `truffledata-bebop` | **Experimental.** Bebop encoding and decoding (general and strict profiles), `bebopc` descriptor loading, in-place rows, arrays and column views, in pure Java |
| `truffledata-cbor` | **Experimental.** [CBOR](docs/CBOR.md) encoding, decoding and schema-bound records for JVM and Native Image |
| `truffledata-jvm` | **Experimental, unreleased.** Read and write [Java Object Serialization](docs/JVM_SERIALIZATION.md) graphs without loading classes or running deserialization hooks |
| `truffledata-v8` | **Experimental, unreleased.** Read and write [V8 serialized values](docs/V8.md), including Node.js `v8.serialize()` data |
| `truffledata-arrow` | **Experimental.** [Arrow IPC](docs/ARROW.md) stream reader and writer, borrowed batches, typed columns and prebuilt natives |
| `truffledata-arrow-bindings` | Generated Myna bindings pulled in by the Arrow adapter |
| `truffledata-kdl` | **Experimental.** KDL 2 node paths, positional arguments and named properties projected into owned rows |
| `truffledata-capnp` | **Experimental.** Unpacked Cap’n Proto frames through your generated Java schema readers |
| `truffledata-rkyv` | **Experimental.** Borrowed rkyv vectors and struct projections, with JVM and static Native Image backends and prebuilt natives |
| `truffledata-rkyv-bindings` | Generated native bindings, pulled in by the rkyv reader |
| `truffledata-toml` | [TOML 1.1](docs/TOML.md) reader and data writer, with JVM and static Native Image backends |
| `truffledata-toml-bindings` | Generated Myna bindings pulled in by the TOML reader |
| `truffledata-bom` | Aligned libraries, drivers and runtime dependencies |

</details>

<details>
<summary>Earlier TruffleData releases and upgrade notes</summary>

Release **0.31.0** adds [CBOR](docs/CBOR.md) encoding and decoding for Java
values and schema-bound records. The experimental module is pure Java.
Its tests exercise both wire directions with kotlinx.serialization.

Release **0.30.0** added custom allocator support for the
[Rust TOML parser](docs/TOML.md#embed-with-cargo), including Windows x64 and Linux x64 musl. This release
adopted Myna 0.30.0 to check and borrow byte-array ranges in opt-in CSV, YAML
and Buffa cells. The cells flags stayed off by default. Myna changed the ABI
fingerprints, so upgrade the Java bindings and native libraries together.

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
`25.5.5-elide.33`. Update the GraalVM repository URL with the BOM. The native libraries stay on
Elide toolchain 2026.11.7 and Myna 0.20.0. See the [0.16.0 notes](docs/RELEASE_0_16_0.md).

Release **0.15.0** updates the native libraries to Elide toolchain 2026.11.7 and the bindings
to Myna 0.20.0. Buffa and the experimental Bebop validator compile Myna’s implementation
checks against the generated Rust records. The shared cells runtime accepts host `BigInteger`
arguments for integer coercion. See the [0.15.0 notes](docs/RELEASE_0_15_0.md).

Release **0.14.0** moves the bindings to Myna 0.19.0. Each seam now declares its status codes, flags,
limits and code tables once, as generated constants shared by C++, Rust and Java, with typed struct and
handle pointers and counted views. It also adds trufflecheck's Truffle and Native Image rules to the
build and fixes a borrowed-payload use-after-free on the JVM and six other bugs. See the
[0.14.0 notes](docs/RELEASE_0_14_0.md).

Release **0.13.1** is a fixes-only release covering YAML (a rapidyaml undefined-behaviour fuzz finding, handler
exceptions, keep-chomped scalars), CSV mapped rows, JDBC `BIT` columns and an unbalanced tape `end()`.
See the [0.13.1 notes](docs/RELEASE_0_13_1.md).

Release **0.13.0** adds experimental [Bebop](docs/BEBOP.md) support as `truffledata-bebop`, with
encoding and decoding in the 2026 indexed wire layout, a strict profile, a `bebopc` descriptor
loader and in-place reads. The other libraries and their natives are built from the same sources
as 0.12.0. See the [0.13.0 notes](docs/RELEASE_0_13_0.md).

Release **0.12.0** moves to Myna 0.18.0 and adopts its ownership model (borrows, resources,
status-reporting creates, held borrows) in the opt-in Myna Truffle cells of Buffa, JSON, YAML and
CSV. Default routes are unchanged. The ABI fingerprints changed, so upgrade native attachments
and bindings together. See the [0.12.0 notes](docs/RELEASE_0_12_0.md).

Release **0.11.0** lands the SVM performance tranche, with protobuf full slab decode
in about 0.52× stock protobuf-java's time, faster CSV typed/string readback, opt-in lazy `CsvText`
cells, faster JSON snapshot ingest, an opt-in Buffa Myna-cells artifact, and
correctness fixes across CSV, tape, Buffa, JSON and YAML. Maven Central remains
deferred under [#28](https://github.com/elide-dev/truffledata/issues/28). See the
[0.11.0 notes](docs/RELEASE_0_11_0.md).

Release **0.10.0** added native YAML APIs, compact JSON readers and streaming,
protobuf slab ownership and projections, allocation-free unknown-field queries,
CSV input windows/channel mapping, and native CSV SDKs with musl builds. Artifacts
are dual MIT/Apache-2.0 licensed and published on Elide Maven and GitHub. Maven
Central publication is deferred after an organization quota rejection, tracked in [#28](https://github.com/elide-dev/truffledata/issues/28).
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
1.86× stock latency in that fixture. Native memory is accounted for separately.
These results do not establish an overall performance win.

</details>

## Performance

The December 29 **GraalVM Native Image** runs used TruffleData with Myna
0.31.0. Each speedup compares the same workload on the same machine across
12 paired runs for HTTP and four for JSON and protobuf.
Wall time and instructions cover the measured loop.
Peak RSS includes process startup and warmup.

| Workload | Compared with | Linux amd64 | macOS arm64 |
| --- | --- | ---: | ---: |
| Protobuf · decode and read a full message | protobuf-java | 1.37× | 1.25× |
| Protobuf · 4 KiB ASCII | protobuf-java | 1.18× | 1.18× |
| Protobuf · 4 KiB repeated UTF-8 | protobuf-java | **8.24×** | **7.09×** |
| Protobuf · 4 KiB varied UTF-8 | protobuf-java | 1.61× | 1.40× |
| Protobuf · open a plan and read once | TruffleData runtime plan | **11.04×** | **13.90×** |
| JSON · open a plan and read once | TruffleData runtime plan | 2.60× | 2.32× |
| JSON · parse and read a typed projection | fastjson2 tree | 1.47× | 1.27× |
| JSON · retained reads with a host call | Jackson tree | 4.30× | 3.33× |
| JSON · retained reads in compiled guest code | Jackson tree | **11.68×** | **11.31×** |
| HTTP/1 · intact response head | httparse | 1.22× | 2.54× |
| HTTP/1 · same head in 32-byte chunks | httparse | 14.17× | 37.34× |
| HTTP/1 · same head in 8-byte chunks | httparse | **28.58×** | **70.74×** |

[Linux amd64 results](docs/images/myna-0.31.0/linux-amd64/measurements.tsv) ·
[macOS arm64 results](docs/images/myna-0.31.0/macos-arm64/measurements.tsv) ·
[JSON and protobuf evidence](benchmarks/results/close-248-20261229/) ·
[HTTP evidence](benchmarks/results/http-buffered-20261229/)

**[Protobuf](#protobuf-and-generated-access).** TruffleData led on time,
instructions and peak RSS by paired median in all 19 cases on both hosts,
including the plan comparison. Four Linux cases had overlapping RSS
ranges across pairs. The generated reader consumes a
`google.protobuf.Type` message through typed getters.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/myna-0.31.0/linux-amd64/protobuf-dark.svg">
  <img alt="Protobuf decode and typed reads on ASCII, repeated and varied 4 KiB UTF-8 fields compared with protobuf-java on Linux amd64" src="docs/images/myna-0.31.0/linux-amd64/protobuf-light.svg">
</picture>

**[Planning](docs/STATIC_PLANS.md).** Both paths open a TruffleData plan
and read one record. Generating the plan at build time cut peak RSS by
57–67% for protobuf and 52–64% for JSON.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/myna-0.31.0/macos-arm64/planning-dark.svg">
  <img alt="Opening a TruffleData protobuf or JSON plan and reading one record with build-time or runtime binding on macOS arm64" src="docs/images/myna-0.31.0/macos-arm64/planning-light.svg">
</picture>

**[JSON](docs/JSON.md).** The host and guest projections read the same
fields from the same 32 retained documents. One host call per document
beat Jackson on all three metrics, with **9.5% lower peak RSS on Linux
and 16.5% lower on macOS**. Compiling the field reads into the guest loop
was faster and used 0.3% and 3.2% more peak RSS than Jackson, respectively.
Ingest includes parsing and beat every measured external reader on all
three metrics in every pair.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/myna-0.31.0/linux-amd64/json-dark.svg">
  <img alt="JSON ingest and retained host and guest projections compared with the fastest measured external reader on Linux amd64" src="docs/images/myna-0.31.0/linux-amd64/json-light.svg">
</picture>

**[HTTP/1](http/).** TruffleData resumes parsing and borrows its field
index. The httparse driver reparses each prefix and returns an owned index.
Both exclude network I/O and body transfer. TruffleData led on all three
paired medians for all three inputs on both hosts. A Linux [24-pair repeat](benchmarks/results/http-buffered-20261229/#one-head-per-replay)
confirmed the time and instruction leads and found peak RSS effectively
tied. With [4,096 fragmented heads held at once](benchmarks/results/http-buffered-20261229/#holding-4096-independent-response-heads),
optional index packing cut peak RSS by 8.9% versus our owning parser.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/myna-0.31.0/macos-arm64/http-dark.svg">
  <img alt="HTTP/1 response head parsing compared with httparse for intact input and 32-byte and 8-byte chunks on macOS arm64" src="docs/images/myna-0.31.0/macos-arm64/http-light.svg">
</picture>

<details>
<summary>Protobuf and JSON on macOS arm64, planning and HTTP on Linux amd64</summary>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/myna-0.31.0/macos-arm64/protobuf-dark.svg">
  <img alt="Protobuf decode and typed reads on ASCII, repeated and varied 4 KiB UTF-8 fields compared with protobuf-java on macOS arm64" src="docs/images/myna-0.31.0/macos-arm64/protobuf-light.svg">
</picture>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/myna-0.31.0/linux-amd64/planning-dark.svg">
  <img alt="Opening a TruffleData protobuf or JSON plan and reading one record with build-time or runtime binding on Linux amd64" src="docs/images/myna-0.31.0/linux-amd64/planning-light.svg">
</picture>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/myna-0.31.0/macos-arm64/json-dark.svg">
  <img alt="JSON ingest and retained host and guest projections compared with the fastest measured external reader on macOS arm64" src="docs/images/myna-0.31.0/macos-arm64/json-light.svg">
</picture>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/myna-0.31.0/linux-amd64/http-dark.svg">
  <img alt="HTTP/1 response head parsing compared with httparse for intact input and 32-byte and 8-byte chunks on Linux amd64" src="docs/images/myna-0.31.0/linux-amd64/http-light.svg">
</picture>

</details>

**Earlier Native Image results on an Apple M5 Max.** These December 2026
measurements predate the Myna 0.31.0 update.

- [Arrow IPC, December 28](benchmarks/results/arrow-prefix-20261228/README.md).
  A full scan of 65,536 long-text rows was **7.02× faster** and used
  **29.7% less peak RSS** than Arrow Java 20 with default settings. Three of
  the 36 cases favored Arrow Java on time.
- [YAML, December 29](benchmarks/results/adapters-20261229-optimized/README.md).
  Loading eight recipe documents in one stream was **4.40× faster** than
  SnakeYAML Engine 3.2 after warmup. This comparison measured elapsed time only.

<details>
<summary>November 30, 2026 · JSON, protobuf, CSV and YAML plans on Linux amd64</summary>

Each suite used the same inputs for runtime and build-time plans. Plan
creation and binding happened before timing. The four suites ran in sequence
on one pinned CPU. Bars show the median of process medians and whiskers
span the observed range. Java heap figures exclude native storage.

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

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/bench-plans-20261130/yaml-dark.svg">
  <img alt="YAML on Native Image: runtime and build-time plans, tape, trees and snapshots on identical records" src="docs/images/bench-plans-20261130/yaml-light.svg">
</picture>

The number-heavy JSON case contains nested coordinate arrays outside the
typed plan schema. The CSV string panels materialize every field as a string.

[Values and ranges](docs/images/bench-plans-20261130/cards.md) ·
[Raw measurements and reproduction](benchmarks/results/bench-plans-20261130/README.md) ·
[Image and source hashes](docs/images/bench-plans-20261130/manifest.json)

</details>

<details>
<summary>November 8, 2026 · Paired Native Image comparisons for 0.10.0</summary>

Each candidate ran against `9a1dcec` on Linux x86-64 with three fresh
processes per image and workload. The images used O2, serial GC and no PGO.
The comparisons predate the final release fixes. Java heap figures
exclude native storage.

![Generic JSON: ingestion, compiled reads, and Java allocation on the same fixture](docs/images/svm-tranche-20261108/comparison-json-generic.svg)

![Protobuf: warm reads versus direct stock and guest interop, with cold-read tradeoffs](docs/images/svm-tranche-20261108/comparison-protobuf.svg)

![Typed JSON ingest gains and the flat/generic control regressions](docs/images/svm-tranche-20261108/comparison-json-typed.svg)

![CSV string fixture changes and retained-batch versus reference-consumer throughput](docs/images/svm-tranche-20261108/comparison-csv.svg)

![Protobuf decode, resident consumption, and Java allocation with ownership differences](docs/images/svm-tranche-20261108/comparison-protobuf-controls.svg)

[Raw evidence](benchmarks/results/svm-tranche-20261108/README.md) ·
[Chart methodology](docs/COMPARISON_BENCHMARKS.md#release-0100-paired-svm-charts) ·
[Source and image hashes](docs/images/svm-tranche-20261108/comparison-manifest.json)

</details>

<details>
<summary>TruffleData 0.3.0–0.5.0 · Generated getters, SQL decoders and protobuf</summary>

The 0.4.0 comparison at `c8ef96a` used a shared native executable. The
88 cases include generated getters, generic access and MySQL and PostgreSQL
integer decoders. SQL measurements cover the decoder functions only.
Java heap counts exclude native memory and compiler threads.

![Generated getters: interpreter reads against stock protobuf](docs/images/generated-access/comparison-generated-interpreter.svg)

![Generated getters: peak JIT reads against stock protobuf](docs/images/generated-access/comparison-generated-peak.svg)

![Generated getters: ingestion Java heap allocation](docs/images/generated-access/comparison-generated-allocations.svg)

![Generic interpreter reads](docs/images/generated-access/comparison-interpreter.svg)

![Generic peak JIT reads](docs/images/generated-access/comparison-peak.svg)

![Generic ingestion allocations](docs/images/generated-access/comparison-allocations.svg)

[Full results and methodology](docs/COMPARISON_BENCHMARKS.md) ·
[Raw measurements](benchmarks/results/svm-comparison-c8ef96a/comparison.json) ·
[Measurement run](https://github.com/elide-dev/truffledata/actions/runs/41776420028)

The 0.5.0 protobuf comparison used shared runners. Generated scalar
projection and Timestamp ProtoJSON were faster than stock. Nested
ingestion and serialization were slower.

![0.5.0 protobuf parse/project peak](docs/images/independent-latest/comparison-projection-peak.svg)

![0.5.0 protobuf binary serialization](docs/images/independent-latest/comparison-serialization.svg)

[120-case comparison](docs/COMPARISON_BENCHMARKS.md#current-generated-graph-comparison) ·
[Dedicated-host profiles](docs/COMPARISON_BENCHMARKS.md#reusing-the-native-buffa-index) ·
[Independent runtime API](docs/CONTRACTS.md#independent-protobuf-runtime-unreleased)

</details>

[0.27.0 protobuf and JSON comparisons](benchmarks/results/perf-0.27.0/README.md) ·
[0.12.0 benchmark cards](docs/COMPARISON_BENCHMARKS.md#release-0120-benchmark-cards)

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
ingestion boundaries. Present null and missing fields have distinct representations.

TruffleData runs on the JVM and GraalVM Native Image. Development builds use
**Myna 0.32.0** for native bindings. The ABI fingerprints changed, so update
the Java bindings and native libraries together. The optional Myna/Buffa backend supports
JVM FFM and static SVM linkage, with Java fallback. The JSON and YAML backends support
the same linkage through native parsers, and YAML also offers a pure-Java kernel.
CSV runs on both runtimes in pure Java, with an optional native structural-index
kernel. Native attachments ship prebuilt for three platforms.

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
are available for both formats, Protobuf, JSON, YAML, CSV and Bebop. The new
[JVM and V8 plans](docs/STATIC_PLANS.md#jvm-and-v8-serialization) prepare descriptor
layouts and property keys for both encoding and decoding. The experimental
KDL 2 reader (`truffledata-kdl`) projects repeated nodes into owned rows using runtime or build-time plans. [Static plans and usage](docs/STATIC_PLANS.md)

> [!WARNING]
> **Bebop support is experimental.** `truffledata-bebop` encodes and decodes
> [Bebop](https://github.com/6over3/bebop-next) values in the 2026 indexed wire layout, with a
> strict profile that accepts one encoding per value and in-place reads for guests. It tracks an
> upstream alpha (`2026.0.0-alpha.6`), its strict profile is not frozen, and its API, wire
> identities and fixtures can change in any release. The static-plan benchmark measures the Java validator. Read the
> [Bebop backend](docs/BEBOP.md) before depending on it.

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
and protobuf text format. Schemaless wire inspection is also available.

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

The extended overload accepts a `Decoder` and `StatementConfigurer`. Elide uses these driver-cooperation points to configure fetch behavior, implement exact conversions or supply a result-specific schema. PostgreSQL cursor fetching and MySQL streaming have driver and transaction requirements. The adapter never changes transaction policy on a borrowed connection. Local batching does not bound a driver's internal buffering.

Ingestion validates every contract. There is no unchecked “trusted” escape hatch. A null, missing field, unsupported value, or incompatible numeric conversion fails rather than manufacturing a default. Cursors are single-pass and thread-confined. Batch and iterator consumption cannot be mixed. Closing a cursor releases pending rows, but already returned rows remain usable.

## Guest access

Elide can put a row or cursor into a guest binding without enabling Java host access. Rows implement member and ordinal access. JDBC cursors implement iterable/iterator messages and an explicit `close()` operation.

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

The internal `DataLibrary` is for cooperating implementations. `ReadLongNode` provides a primitive read with a bounded schema/ordinal cache. It belongs beneath an adopted Truffle root or parent node and is not a host-side replacement for the public interop API.

## Representations and semantics

| Representation | Ownership and specialization |
| --- | --- |
| `Batch` | Immutable snapshots with primitive INT64 columns and independent null/missing state |
| `StaticLayout` | Language-owned immutable records with final narrow integer, floating point and boolean properties |
| `DynamicRecord` | Live `DynamicObject` view with cached shape-aware access and validation of mutable values |
| `ProtoPlan` / `ProtoRow` | Lossless protobuf contracts, separate presence, compact scalars and generated access |
| Buffa `TypedRow` | Scoped borrowed typed views with inline small integer records and borrowed bytes |
| `JsonMessage` / `TapeSnapshot` | Scoped native JSON index or its immutable heap copy, with ordered members and exact number tokens |
| `CsvBatch` / `CsvRow` | Immutable, unconfined CSV batches over retained input, with string spans unescaped on read and primitive INT64/FLOAT64/BOOLEAN columns |
| `DataArray` | Sequences without a column schema |

`DataNull` is the interop null object, and `Missing` is an internal presence marker.
Missing fields raise the appropriate interop access error. `ExactNumber` preserves
unsigned 64-bit integers and exact decimal values without silently rounding.

LOBs, vendor-specific JDBC values, dates/times and arbitrary host objects require
explicit adapter policies. Unsupported objects are rejected. See
[RPC contracts](docs/RPC.md) for guest request and reply handling.

## Build and verify

Bazelisk selects the pinned Bazel version. **Bazel is the only build system.**
Builds default to BuildBuddy Linux amd64 remote execution and caching, with pinned
JDKs, native toolchains and executor images. Keep credentials outside source control.

```sh
bazel build //core:core //jdbc:jdbc //protobuf:protobuf
bazel test //...
bazel test //tests:compiled --nocache_test_results
```

Gazelle generates source membership, and dependency boundaries remain explicit. See
[Bazel setup](docs/BAZEL.md) for configuration, local execution and target generation.

Reusable CI workflows use pinned actions and runner hardening. They check these areas.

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
| [Build-time plans](docs/STATIC_PLANS.md) | Generated plans, reader setup and examples for JVM, V8, rkyv, Cap’n Proto and KDL |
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
