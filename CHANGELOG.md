# Changelog

## [0.27.1](https://github.com/elide-dev/truffledata/compare/v0.27.0...v0.27.1) (2026-12-18)


### Bug Fixes

* **bebop:** constrain INT128/UINT128 schema fields to their 128-bit integer domain ([#205](https://github.com/elide-dev/truffledata/issues/205)) ([e6ea8e7](https://github.com/elide-dev/truffledata/commit/e6ea8e74dbb3d849bcc97d7a9ef7cd3b98ed17bf))
* **csv:** end a caller-open record before emitting the deferred printBatch header ([#199](https://github.com/elide-dev/truffledata/issues/199)) ([cda88aa](https://github.com/elide-dev/truffledata/commit/cda88aa371703b91a70760d5abbe83d9870d3eeb))
* **protobuf:** accept canonical lowercase group field names in text format ([#207](https://github.com/elide-dev/truffledata/issues/207)) ([5dea7af](https://github.com/elide-dev/truffledata/commit/5dea7afbfa5ee4b35fc846251802deeb3f9a80ca))
* **protobuf:** accept well-known-type Any payloads with only [@type](https://github.com/type) ([#206](https://github.com/elide-dev/truffledata/issues/206)) ([7e77b29](https://github.com/elide-dev/truffledata/commit/7e77b29b62d7322d5731bd740f408eb777e48568))
* **protobuf:** always serialize map-entry key/value even when default ([#202](https://github.com/elide-dev/truffledata/issues/202)) ([3fefeaf](https://github.com/elide-dev/truffledata/commit/3fefeafeea23dd62cd0855a2e8d8e1b3b43569a5))
* **protobuf:** make slab byte budget schema-aware in SlabLimits.forInput ([#201](https://github.com/elide-dev/truffledata/issues/201)) ([749bbb7](https://github.com/elide-dev/truffledata/commit/749bbb70045321a287a493c398fb62fa7700700f))
* **protobuf:** reject oneof fields in non-VALUE well-known-type schemas ([#200](https://github.com/elide-dev/truffledata/issues/200)) ([8f78a44](https://github.com/elide-dev/truffledata/commit/8f78a4417867da84d523e3a3e0e43a40d4aeb6ff))
* **tape:** answer span-0 numbers on alias-free formats from compact value ([#203](https://github.com/elide-dev/truffledata/issues/203)) ([2b02139](https://github.com/elide-dev/truffledata/commit/2b021394203accf8980a7784e4ff067e7bdc381f))
* **tape:** end the streamed borrow before clearing tracking in retainStreamed ([#204](https://github.com/elide-dev/truffledata/issues/204)) ([4653885](https://github.com/elide-dev/truffledata/commit/46538858f9941585a864e98ef9fdb5976e0dfd8f))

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
