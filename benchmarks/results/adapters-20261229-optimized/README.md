# Host serialization adapters · optimized capture · 2026-12-29

[Reproduce the comparison](../../adapters/README.md) · [Raw samples](samples.csv) · [Initial adapter results](../adapters-20261229/README.md)

**All nine Native Image cases took less time than stock in each of three forks.** Median paired time savings ranged from 7% for Kotlin string reads to 77% for YAML streams. On the JVM, six cases won. Kotlin string reads took 2% longer and byte reads were effectively tied.

The unchanged harness ran against local Maven jars and static archives built from the production sources in `401e1f7d`. The machine was an Apple M5 Max running macOS arm64 with Elide GraalVM CE 25.7.0-elide.16 (JDK 25.0.5.1+2), O2 compatibility target and no PGO. Peers were Kotlin 2.5.0, kotlinx.serialization 1.13.0, Jackson 2.23.1 and SnakeYAML Engine 3.2. The Kotlin adapter was compiled against core 1.9.0. Generated Kotlin checks and differential output checks passed.

Each row reports median elapsed nanoseconds per full operation including materialization. The paired ratio is the median of 24 adapter/stock pairs. **Below 1 favors TruffleData.** The range spans the three independent process medians. Compare the two implementations within a capture. Workstation load varies between runs.

| Runtime | Case | Bytes | Stock ns | Adapter ns | Paired ratio | Fork range |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| svm | facet-read | 1541 | 9,084 | 8,484 | 0.93 | 0.92–0.94 |
| svm | facet-write | 1541 | 3,994 | 2,611 | 0.65 | 0.65–0.66 |
| svm | facet-utf8 | 1541 | 9,630 | 7,447 | 0.78 | 0.76–0.78 |
| svm | facet-session | 1541 | 9,515 | 7,030 | 0.74 | 0.74–0.75 |
| svm | scripts-read | 1349 | 7,043 | 5,107 | 0.73 | 0.72–0.73 |
| svm | jackson-tree | 1349 | 4,455 | 3,901 | 0.87 | 0.85–0.89 |
| svm | jackson-utf8 | 1349 | 3,346 | 2,890 | 0.87 | 0.85–0.87 |
| svm | aube-load | 14836 | 954,284 | 435,704 | 0.46 | 0.44–0.47 |
| svm | recipe-stream | 1672 | 70,792 | 16,055 | 0.23 | 0.23–0.23 |
| jvm | facet-read | 1541 | 4,443 | 4,565 | 1.02 | 1.01–1.04 |
| jvm | facet-write | 1541 | 1,499 | 931 | 0.62 | 0.55–0.69 |
| jvm | facet-utf8 | 1541 | 3,147 | 3,137 | 1.00 | 0.98–1.01 |
| jvm | scripts-read | 1349 | 1,487 | 1,226 | 0.82 | 0.75–0.84 |
| jvm | jackson-tree | 1349 | 2,364 | 1,891 | 0.81 | 0.78–0.82 |
| jvm | jackson-utf8 | 1349 | 2,277 | 1,940 | 0.86 | 0.84–0.93 |
| jvm | aube-load | 14836 | 559,378 | 412,779 | 0.74 | 0.73–0.75 |
| jvm | recipe-stream | 1672 | 37,188 | 31,034 | 0.83 | 0.83–0.84 |

## Interpreting the measurements

The workload repeats a document in each process. Kotlin writing learns one bounded sequence of checked events and field names. It serializes the model on every call and emits fresh scalar values. Jackson reuses verified field names. For this compact UTF-8 manifest it learns the structure from the first Myna parse and then validates each input against that layout. This row measures the warmed adapter, not the cost of building a new native tape on every read. Kotlin byte reads still use the static native decoder, including the scoped session case.

The measurements exclude first use, rotating schemas, application I/O and downstream processing. They do not establish allocation, compiled-graph or end-to-end Elide improvements. A useful integration check would rotate real manifests and vary recipe names and optional fields. The strict scripts probe still cannot replace a permissive package parser. Jackson remains a comparison case without a confirmed direct host call site. Check YAML documents for tags, aliases and key types before migrating either loader.
