# Changelog

## [1.3.0](https://github.com/elide-dev/truffledata/compare/v1.2.0...v1.3.0) (2027-01-02)


### Features

* add JVM and V8 serialization with shared graph access and build-time plans ([b44c03b](https://github.com/elide-dev/truffledata/commit/b44c03b19fcba6b64f78c3b575d61c090fbeefc4)), refs [#266](https://github.com/elide-dev/truffledata/issues/266)

## [1.2.0](https://github.com/elide-dev/truffledata/compare/v1.1.0...v1.2.0) (2026-12-30)


### Features

* **kotlinx:** support Elide JSON models and generate typed plans with KSP ([e648d9e](https://github.com/elide-dev/truffledata/commit/e648d9ec123eef925b9103764842c0d23b469dd8))


### Bug Fixes

* **json:** preserve virtual thread binds and retain only packed key bytes in the image ([2f1fba3](https://github.com/elide-dev/truffledata/commit/2f1fba38fea0f3f6cb6f1229eccc9607992a3b46))


### Performance Improvements

* **http:** bound header storage and avoid repeat spills on growing prefixes ([f0c287d](https://github.com/elide-dev/truffledata/commit/f0c287d85e2907a85662209ba0db261cc18c615b))
* **http:** lend the field index and skip work on incomplete lines ([118857a](https://github.com/elide-dev/truffledata/commit/118857a5e7c53470e30e6636543158b28b037728))
* **http:** pack retained field indexes into seven bytes per field ([22abf7c](https://github.com/elide-dev/truffledata/commit/22abf7cc0fc6712f8f52ba2618f660d414a04774))
* **json:** bind small image-built schema plans with one pin and a stack template ([bf8cd9e](https://github.com/elide-dev/truffledata/commit/bf8cd9e8dcc9a18002485895791f3626ef55d2f0))
* **json:** distinguish shared initial bytes in the typed key dispatch table ([92c572b](https://github.com/elide-dev/truffledata/commit/92c572b76abe34989c7d3fe46d5353087474808a))
* **json:** prepack static plans and speed up small-record key lookup ([#248](https://github.com/elide-dev/truffledata/issues/248)) ([70ad8d7](https://github.com/elide-dev/truffledata/commit/70ad8d7b9765a69fde2dccc1d1f699586ab497ff))
* **json:** prepare typed metadata and keep projection during warmup in host code ([62d066e](https://github.com/elide-dev/truffledata/commit/62d066ed1a7172ba3a5674e1e9d1edd7ba94156d))
* **json:** relocate short keys with the descriptors to remove the last bind pin ([b6c5de2](https://github.com/elide-dev/truffledata/commit/b6c5de2ae99726dd4cbf4419cc3f1ff7ae133222))
* **json:** retain the single key pin for faster repeated ingestion ([8b5488f](https://github.com/elide-dev/truffledata/commit/8b5488f0e0786c2ec5c575a75a688a8d63f54949))
* **json:** skip hash node allocation for records with up to 16 fields ([57606f8](https://github.com/elide-dev/truffledata/commit/57606f8fdd4575a2065d8f47c747b01f7b78c146))
* **protobuf:** skip the redundant ASCII scan on AArch64 ([d16e63b](https://github.com/elide-dev/truffledata/commit/d16e63b02aef718052f9bec15a37d18d4742ab2e))
* reduce JSON, protobuf and HTTP costs and refresh benchmark cards ([#249](https://github.com/elide-dev/truffledata/issues/249)) ([f1c5046](https://github.com/elide-dev/truffledata/commit/f1c50466d7ce09f65bbb1a3f9b5288cc07011954))

## [1.1.0](https://github.com/elide-dev/truffledata/compare/v1.0.0...v1.1.0) (2026-12-29)


### Features

* add Kotlin serialization, Jackson 2 and SnakeYAML-style adapters ([308b5fd](https://github.com/elide-dev/truffledata/commit/308b5fdcbcd5e8b521347dd11955c239340790a5))


### Performance Improvements

* specialize repeated serialization shapes and walk checked JSON tapes directly ([5eeb478](https://github.com/elide-dev/truffledata/commit/5eeb478dd2505b5cf2171640da7040a77e676278))

## [1.0.0](https://github.com/elide-dev/truffledata/compare/v0.33.0...v1.0.0) (2026-12-29)


### ⚠ BREAKING CHANGES

* **truffle:** separate Truffle-free wire and plan modules from truffledata-truffle

### Features

* **json,protobuf:** drop Gson, add host/editor JsonCodec, subtree JsonPlan, and proto2 extend folding ([82ffe6e](https://github.com/elide-dev/truffledata/commit/82ffe6e6b30da4a134eb12134b986f177e5aee53))
* package HTTP and share JSON codecs with ProtoJSON ([#242](https://github.com/elide-dev/truffledata/issues/242)) ([7958e4f](https://github.com/elide-dev/truffledata/commit/7958e4fd4417c303574a17e399cbca8975b5cea6))
* **truffle:** separate Truffle-free wire and plan modules from truffledata-truffle ([d9c1ba8](https://github.com/elide-dev/truffledata/commit/d9c1ba8d3cfebebd4b9d50e8c049023c82683e04))


### Bug Fixes

* **samples:** project guest ProtoRow views in gRPC HealthRows and StreamingRows ([29cca06](https://github.com/elide-dev/truffledata/commit/29cca064acb20a2251fc846923af2e66518bbd0b))
* **truffle,protobuf:** preserve Native Image blocklist and PE graph bounds across split modules ([7afebcd](https://github.com/elide-dev/truffledata/commit/7afebcd63ce993ab84b44dacaa18a73c1d0d373b))
* **truffle,tape,buffa:** restore SVM boundaries, PE specialization, and coverage contract ([011cfe6](https://github.com/elide-dev/truffledata/commit/011cfe6a11ef20b10ebb23b5815764fe9efacc51))
* **truffle:** resolve export Javadoc and complete the Bemo sample classpath ([bc59d06](https://github.com/elide-dev/truffledata/commit/bc59d062554f5445a8af8c151fa50a9cf832441f))


### Performance Improvements

* **truffle,core,bench:** eliminate native-aot regressions across split row, interop, and batch ingest paths ([1101961](https://github.com/elide-dev/truffledata/commit/11019611be81e05836df59c4a5f3704c1cfcca80))

## [0.33.0](https://github.com/elide-dev/truffledata/compare/v0.32.0...v0.33.0) (2026-12-29)


### Features

* **grpc:** ship streaming guest services and native message framing ([#238](https://github.com/elide-dev/truffledata/issues/238)) ([7568448](https://github.com/elide-dev/truffledata/commit/7568448ab6de28e2d56187fbeb5e169a4d3b95ec))


### Bug Fixes

* **release:** build the signed commit when main advances before dispatch ([#235](https://github.com/elide-dev/truffledata/issues/235)) ([221cbf8](https://github.com/elide-dev/truffledata/commit/221cbf89b0b7cf4eca06791c324011efc5c16139))


### Performance Improvements

* **build:** use the prebuilt protobuf compiler for contracts and fixtures ([#233](https://github.com/elide-dev/truffledata/issues/233)) ([32b4613](https://github.com/elide-dev/truffledata/commit/32b46132b6bfeb9d7ff44128606b130bb1a2f025))
* **ci:** reuse extracted repositories from BuildBuddy ([#232](https://github.com/elide-dev/truffledata/issues/232)) ([84e81bf](https://github.com/elide-dev/truffledata/commit/84e81bf8144ebe9d08b042a4834eef4150bb3954))

## [0.32.0](https://github.com/elide-dev/truffledata/compare/v0.31.0...v0.32.0) (2026-12-28)


### Features

* **arrow:** ship experimental Arrow IPC streams for Truffle and Native Image ([#230](https://github.com/elide-dev/truffledata/issues/230)) ([5985ef9](https://github.com/elide-dev/truffledata/commit/5985ef9cc393f59696f0dd86abcfcd0cb7320e23))


### Bug Fixes

* **ci:** route Bazel actions to self-hosted BuildBuddy executors ([#229](https://github.com/elide-dev/truffledata/issues/229)) ([4c93c51](https://github.com/elide-dev/truffledata/commit/4c93c51ec5ad11fed235657bffed5aca133fdfca))

## [0.31.0](https://github.com/elide-dev/truffledata/compare/v0.30.0...v0.31.0) (2026-12-27)


### Features

* **cbor:** add a Java codec and schema-bound records with kotlinx.serialization interop tests ([#226](https://github.com/elide-dev/truffledata/issues/226)) ([67f4022](https://github.com/elide-dev/truffledata/commit/67f4022d19427254863e7db286aa62d5ef57a661))

## [0.30.0](https://github.com/elide-dev/truffledata/compare/v0.29.0...v0.30.0) (2026-12-26)


### Features

* **native:** embed TOML with Cargo and adopt Myna 0.30 checked ranges on GraalVM .16 ([#224](https://github.com/elide-dev/truffledata/issues/224)) ([8e102d3](https://github.com/elide-dev/truffledata/commit/8e102d35bd0ec4a383a6166055b1dde0bbc61cb5)), refs [#223](https://github.com/elide-dev/truffledata/issues/223)

## [0.29.0](https://github.com/elide-dev/truffledata/compare/v0.28.3...v0.29.0) (2026-12-23)


### Features

* **toml:** add a Rust-backed TOML 1.1 reader and Java data writer ([#221](https://github.com/elide-dev/truffledata/issues/221)) ([581bbc9](https://github.com/elide-dev/truffledata/commit/581bbc98be68a3052f6cb4199caa7613fff4fffd))

## [0.28.3](https://github.com/elide-dev/truffledata/compare/v0.28.2...v0.28.3) (2026-12-21)


### Bug Fixes

* restore Cargo native builds and gate direct guest calls ([#218](https://github.com/elide-dev/truffledata/issues/218)) ([303bc37](https://github.com/elide-dev/truffledata/commit/303bc37e5fbff2d2b6bf06e18dfbd90b92a3b966)), refs [#37](https://github.com/elide-dev/truffledata/issues/37) [#93](https://github.com/elide-dev/truffledata/issues/93) [#154](https://github.com/elide-dev/truffledata/issues/154) [#88](https://github.com/elide-dev/truffledata/issues/88)

## [0.28.2](https://github.com/elide-dev/truffledata/compare/v0.28.1...v0.28.2) (2026-12-21)


### Bug Fixes

* support virtual-thread YAML parsing, correct Trufflecheck and update toolchains ([#213](https://github.com/elide-dev/truffledata/issues/213)) ([6a5138c](https://github.com/elide-dev/truffledata/commit/6a5138c2f69b5d1a00cc47edb3863fd69939dadf)), refs [#212](https://github.com/elide-dev/truffledata/issues/212) [#142](https://github.com/elide-dev/truffledata/issues/142) [#143](https://github.com/elide-dev/truffledata/issues/143) [#144](https://github.com/elide-dev/truffledata/issues/144) [#145](https://github.com/elide-dev/truffledata/issues/145) [#146](https://github.com/elide-dev/truffledata/issues/146) [#164](https://github.com/elide-dev/truffledata/issues/164) [#165](https://github.com/elide-dev/truffledata/issues/165) [#169](https://github.com/elide-dev/truffledata/issues/169)

## [0.28.1](https://github.com/elide-dev/truffledata/compare/v0.28.0...v0.28.1) (2026-12-18)

### API documentation

* Browse the [Elide Doclet 0.10.0](https://github.com/elide-dev/doclet/releases/tag/v0.10.0) reference offline by extracting a Javadoc JAR and opening `index.html`. Each JAR also includes Markdown pages, `llms.txt`, `llms-full.txt` and `api.json`.

### Fixes

* Update the shared Truffle cells runtime to [Myna 0.28.1](https://github.com/elide-dev/myna/releases/tag/v0.28.1). A failing parent destructor no longer prevents sibling cleanup. Call-scoped coercions report guest errors for buffers without a size, and strict unsigned parameters accept raw bits from results and constants.
* The four cells routes remain opt-in. GraalVM and the Elide toolchain are unchanged.

## [0.28.0](https://github.com/elide-dev/truffledata/compare/v0.27.0...v0.28.0) (2026-12-18)

### Guest JSON

* Fresh JSON sessions allocate smaller shared text buffers for wide UTF-16 and unescaped ASCII guest strings on Native Image. Shallow exports start with eight stack entries and grow to the existing depth limit.
* [PR #210](https://github.com/elide-dev/truffledata/pull/210) measured 15–30% fewer managed bytes per parse on three fixtures against `749bbb70`. The direct session probe included creation and close. The two 1 KiB inputs were about 3% faster, while the 16 KiB result was flat. These figures predate the dependency refresh and do not measure end-to-end JavaScript performance.

### YAML

* Try an experimental Rust parser behind the existing YAML decoder with [the opt-in Bazel targets](https://github.com/elide-dev/truffledata/blob/v0.28.0/yaml/native/README.md#pure-rust-parser-backend-opt-in-evaluation). Published native libraries still use rapidyaml. The shared C++ handler applies schema, alias and resource policies. There is no Native Image performance claim.

### Fixes

* Reject malformed Cap’n Proto root pointers with `DecodeException` on both single-segment and multi-segment frames.
* Size protobuf slab budgets using the schema, retain default map keys and values on the wire, accept lowercase group names in text format and handle type-only well-known `Any` payloads. Reject invalid oneofs in well-known types.
* End streamed borrows before clearing tracking, read compact numbers without source spans on alias-free formats, enforce Bebop’s 128-bit integer bounds and finish open CSV records before writing deferred headers.

### Dependencies

* The BOM targets Elide GraalVM `25.7.0-elide.8`. Update the GraalVM repository URL alongside the BOM. Myna remains at 0.28.0 and the Elide toolchain at 2026.12.3.
* Update simdjson to 5.4.1, including the standalone JSON crate, and refresh the Bazel, Rust and Java test dependencies.

## [0.27.0](https://github.com/elide-dev/truffledata/compare/v0.26.0...v0.27.0) (2026-12-17)

### Features

* Use generated JVM views for nested RPC messages, map entries and repeated fields. Decode compact integer requests directly from transport windows, retain unknown fields in owned storage and size immutable replies once. See the [RPC guide](https://github.com/elide-dev/truffledata/blob/v0.27.0/docs/RPC.md).
* Reuse certified logical totals for internally produced owning Buffa sessions. Projected, uncertified and over-budget inputs keep the checked traversal.
* Validate UTF-8 JSON in a session without constructing a document. Read primitive fields with prepared paths, expose lazy typed strings to Truffle guests and write compact UTF-8 into caller-owned arrays while preserving numeric tokens and string escapes. See the [JSON guide](https://github.com/elide-dev/truffledata/blob/v0.27.0/docs/JSON.md).
* Read exact decimals directly from numeric token spans, including the original scale. Handle incomplete NDJSON fragments without throwing on each feed and accept large UTF-8 limits for wide guest strings.
* Track direct RPC payloads, strict JSON validation and compact output in continuous simulation. The [Native Image comparison suite](https://github.com/elide-dev/truffledata/blob/v0.27.0/docs/BENCHMARKS.md) covers JS replies, typed and generic access, text sizes, exact decimals, numeric scans and fragmented NDJSON. See [measurements and remaining gaps](https://github.com/elide-dev/truffledata/blob/v0.27.0/benchmarks/results/perf-0.27.0/README.md).

## [0.26.0](https://github.com/elide-dev/truffledata/compare/v0.25.0...v0.26.0) (2026-12-16)

### Features

* **protobuf:** Bind services from descriptor sets or generated JVM contracts with shared message plans and all four RPC cardinalities. Validate guest replies directly from JavaScript objects and Python dictionaries.
* **codegen:** Generate JVM service interfaces and typed views, TypeScript declarations and Python protocols and reply dictionaries. Java remains the default. See the [RPC guide](https://github.com/elide-dev/truffledata/blob/v0.26.0/docs/RPC.md).
* **integration:** Exercise owned and borrowed inputs, durable replies and native output buffers. Track five RPC operations in native CPU simulation. Transport and scheduling are tracked in [runtime #3958](https://github.com/elide-dev/runtime/issues/3958).

## [0.25.0](https://github.com/elide-dev/truffledata/compare/v0.24.0...v0.25.0) (2026-12-16)

### Features

* **protobuf:** Reserve space with `ProtoPlan.encodedSize` and write durable rows directly into caller-owned heap or off-heap windows with `ProtoPlan.encodeInto`. The existing `decode(ByteBuffer)` returns an owned row.
* **samples:** Run a generated grpc-java Health client against unary and server-streaming row handlers, or pass a decoded native payload to a JavaScript guest. See the [integration examples](https://github.com/elide-dev/truffledata/tree/v0.25.0/samples/grpc) ([#183](https://github.com/elide-dev/truffledata/issues/183)).
* **benchmarks:** Track runtime plan binding and direct-buffer round trips separately in native CPU simulation. No transport speedup is claimed.

## [0.24.0](https://github.com/elide-dev/truffledata/compare/v0.23.0...v0.24.0) (2026-12-16)


### Features

* **build:** use Banda Preview 4 through Bazelisk and the rules_elide JavaBuilder adapter for Java 25.
* **deps:** adopt GraalVM 25.7.0-elide.7, toolchain 2026.12.3 and Myna 0.28.0.


### Bug Fixes

* **bebop:** publish the native validator program safely with volatile ([331305a](https://github.com/elide-dev/truffledata/commit/331305a1d83a7f3904dc0bb512e93d4f45f0fe9f))
* **buffa:** reuse the scoped JVM slab segment for session reads ([898d454](https://github.com/elide-dev/truffledata/commit/898d4549a5473192d1848aec9e8edc195cdc1391))
* close private CSV mapping on Error in Path overloads ([40494a7](https://github.com/elide-dev/truffledata/commit/40494a7d25b4f4e0d987a2cf7d7880ef93d847b0))
* **core:** bound ExactNumber integer conversion and keep huge exponents from expanding ([0e02811](https://github.com/elide-dev/truffledata/commit/0e028113cbd5609d77ce42b71170e594a818683a))
* **core:** bound scaled zero display and guard extreme integer scales ([b761c2a](https://github.com/elide-dev/truffledata/commit/b761c2a0e1d79bb018f9fed52c630d49545d94d2))
* **csv:** drop consumed tail of whitespace-leading multi-byte delimiters ([6d92b06](https://github.com/elide-dev/truffledata/commit/6d92b068f3450f9c710ca416267467f0b670cdeb))
* **jdbc:** map PostgreSQL bit(n&gt;1) to ANY in JdbcContracts.describe ([9cbedd7](https://github.com/elide-dev/truffledata/commit/9cbedd7a7588d799798ca5803f7476362b3d4179))
* **protobuf:** reject invalid ordinals in typed DataLibrary reads ([22ad947](https://github.com/elide-dev/truffledata/commit/22ad9476221b6931be104b217ccc18accb72a838))
* **protobuf:** validate BOOL slot encoding and read full word in SlabRow.value() ([645d518](https://github.com/elide-dev/truffledata/commit/645d518bcdb4c1ef2f114d553dd777e0e5669196))
* **protobuf:** zero-extend uint32/fixed32 protovalidate rule thresholds &gt;= 2^31 ([e651f6c](https://github.com/elide-dev/truffledata/commit/e651f6c1cb93b777834d5080ca97907d84035f80))
* **tape:** bound DECIMAL parse guard on pooled text length to block 0 raw span bypass ([0130bb3](https://github.com/elide-dev/truffledata/commit/0130bb3b37d79388cb236745ee139f7a523ab927))
* **yaml:** reject core tags that contradict a string scalar ([8bcf5bd](https://github.com/elide-dev/truffledata/commit/8bcf5bdbe4ec5075e4d67740c38b10478fe15b3c))
* **yaml:** surface policy-vs-policy divergences in kernel differential test ([3c0e97c](https://github.com/elide-dev/truffledata/commit/3c0e97c2a2dda3285f71261f5072f009e31dbdf9))

## [0.23.0](https://github.com/elide-dev/truffledata/compare/v0.22.0...v0.23.0) (2026-12-08)


### Features

* **deps:** update GraalVM, Myna and the native toolchain for 0.23.0 ([97d041a](https://github.com/elide-dev/truffledata/commit/97d041a64ca17a179fb46ee92e0f030cb95d9797))
* **deps:** update the GraalVM and native release baseline ([7520cc4](https://github.com/elide-dev/truffledata/commit/7520cc46ed204cfad06e7133c64088f7d36f1e51))


### Bug Fixes

* **buffa:** check the nested schema index before unboxing ([d0bb1a6](https://github.com/elide-dev/truffledata/commit/d0bb1a6230d1bb3c4f59405224f51d30bd18946b))
