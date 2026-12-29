# Host serialization adapters · 2026-12-29

[Workload sources and reproduction](../../adapters/README.md) · [Raw paired samples](samples.csv)

The local Maven jars and archives came from tree `7764c7a9a4caee833b70a04a629e1be0a8be983b` (adapter commit `f5d2b885`). The run used an Apple M5 Max on macOS arm64, Elide GraalVM CE 25.7.0-elide.16 (JDK 25.0.5.1+2), O2 compatibility target, no PGO, Kotlin 2.5.0, kotlinx.serialization 1.13.0, Jackson 2.23.1 and SnakeYAML Engine 3.2. The Kotlin adapter was compiled against core 1.9.0 and consumed with runtime's 1.13.0. Generated Kotlin checks and all differential output comparisons passed.

Times are median nanoseconds per complete codec operation, including materialization. The ratio is the median of the 24 paired adapter/stock times, so **below 1 favors the adapter**. The range spans the three per-process median ratios. Ratios can differ from dividing the two time columns. This was a shared workstation with other builds active. Treat the short windows and variable JVM warmup as exploratory. No allocation, graph, startup or whole-Elide result is implied.

| Runtime | Case | Bytes | Stock ns | Adapter ns | Paired ratio | Fork range |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| svm | facet-read | 1541 | 11,608 | 13,743 | 1.18 | 1.12–1.20 |
| svm | facet-write | 1541 | 5,269 | 12,452 | 2.38 | 2.37–3.16 |
| svm | facet-utf8 | 1541 | 12,528 | 15,405 | 1.20 | 1.19–1.21 |
| svm | facet-session | 1541 | 12,490 | 14,101 | 1.11 | 0.93–1.15 |
| svm | scripts-read | 1349 | 8,935 | 8,125 | 0.91 | 0.90–1.13 |
| svm | jackson-tree | 1349 | 5,921 | 11,622 | 2.00 | 1.96–2.20 |
| svm | jackson-utf8 | 1349 | 4,623 | 13,052 | 2.70 | 2.62–2.73 |
| svm | aube-load | 14836 | 1,241,845 | 531,108 | 0.42 | 0.42–0.44 |
| svm | recipe-stream | 1672 | 83,684 | 18,365 | 0.23 | 0.22–0.23 |
| jvm | facet-read | 1541 | 4,597 | 6,525 | 1.44 | 1.42–1.74 |
| jvm | facet-write | 1541 | 1,778 | 3,262 | 1.87 | 1.82–1.90 |
| jvm | facet-utf8 | 1541 | 3,232 | 5,026 | 1.52 | 1.42–1.57 |
| jvm | scripts-read | 1349 | 1,486 | 1,893 | 1.28 | 1.27–1.29 |
| jvm | jackson-tree | 1349 | 2,402 | 4,435 | 1.84 | 1.80–1.88 |
| jvm | jackson-utf8 | 1349 | 2,258 | 4,141 | 1.88 | 1.85–1.88 |
| jvm | aube-load | 14836 | 661,558 | 488,109 | 0.75 | 0.72–0.91 |
| jvm | recipe-stream | 1672 | 44,051 | 34,732 | 0.85 | 0.84–1.10 |

## What to try in runtime

Prioritize the two plain-data YAML loaders. Both are faster in each native fork, even including creation and close. Retain the input guards and check real-world lockfiles and recipe catalogs for aliases, tags and key types before rollout. These results do not cover the existing guest-language YAML backend.

Keep the existing Kotlin facet codec for now. Reusing a native session was insufficient for a consistent win against decoding bytes to text and calling stock Json. The strict scripts probe changes direction between forks and cannot cover the current permissive package grammar. The Jackson controls are slower on both inputs. No direct host ObjectMapper migration site was found.
