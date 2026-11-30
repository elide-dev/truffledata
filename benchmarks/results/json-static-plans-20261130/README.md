# JSON Schema static plans on Native Image

| Work per document | Static ns/op | Dynamic ns/op | Static heap B/op | Dynamic heap B/op |
| --- | ---: | ---: | ---: | ---: |
| Open plan, decode, read ID, close record and plan | 1,038.7 | 1,724.3 | 328 | 1,520 |
| Reuse bound plan, decode, read ID, close record | 385.7 | 383.1 | 112 | 112 |

The static layout cuts the first workload's elapsed time by 40% and saves 1,192 Java heap bytes per document. The reused plans show similar throughput and identical Java heap allocation. Both routes bind the same native tables and use the same simdjson structural parser and typed slot writer. Dynamic compilation starts with the same already-constructed Java schemas. Neither route parses schema text inside the timed loop.

One Apple M5 Max, macOS arm64, repository GraalVM CE 25.5.5-elide.33, optimization level 2, compatibility architecture, Serial GC, no PGO. Five processes each ran two warmup rounds and seven measured rounds, rotating the order of four cases. Each case decodes the same nested UTF-8 event 20,000 times and checks the ID checksum. Figures are medians of the five per-process medians. The thread allocation counter was calibrated against an escaped 1 MiB array. Its totals cover Java heap allocations only. [Raw rounds](svm.csv)

To reproduce one process:

```sh
bazelisk build --config=local //tests/jsonplans:native
bazel-bin/tests/jsonplans/json_plans --measure
```
