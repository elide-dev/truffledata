# Build-time plans on Native Image

One Apple M5 Max, macOS arm64, repository GraalVM CE 25.5.5-elide.33, optimization level 2, Serial GC, compatibility architecture, no PGO. Each cell lists **guest compilation disabled / guest compilation enabled**. Times include entry to and return from the Truffle read root. Five forks per mode, alternating order, seven timed rounds per fork. Figures are medians of per-fork medians.

| Format | Decode + read, ns/row | Retained read, ns/row | Decode + read, heap B/row | Retained read, heap B/row |
| --- | ---: | ---: | ---: | ---: |
| JSON | 141.9 / 137.8 | 16.8 / 7.9 | 152 / 120 | 40 / 8 |
| Protobuf | 210.6 / 202.7 | 16.0 / 7.5 | 592 / 560 | 40 / 8 |
| rkyv | 33.7 / 25.0 | 10.9 / 6.7 | 96 / 64 | 40 / 8 |
| Bebop | 38.2 / 31.5 | 14.2 / 6.7 | 176 / 144 | 40 / 8 |
| YAML | 975.5 / 973.4 | 15.1 / 7.5 | 152 / 120 | 40 / 8 |
| CSV | 137.3 / 130.8 | 14.3 / 6.9 | 1472 / 1440 | 40 / 8 |
| Cap’n Proto | 79.4 / 70.3 | 15.6 / 9.3 | 376 / 336 | 48 / 8 |

Each format reads one numeric ID. Documents differ in size, encoding and ownership. Decode includes reading the ID and closing any scoped result. Retained reads alternate between two live results. Plans, native handles and fixtures were prepared before each measurement; the results establish a baseline for these paths. The thread counter measures Java heap allocation, including the numeric result returned to the host. The runner checks the sum for every 256 operations and observes guest compilation inside the read root. [Raw rounds](rounds.csv)

| Format | Input per decode |
| --- | --- |
| JSON | 8–10 UTF-8 bytes, one required integer property |
| Protobuf | 2–3 wire bytes, field 1 present on the existing five-field Native message |
| rkyv | 12 bytes, one-element archived u32 vector |
| Bebop | 8 bytes, one int64 struct field, general profile |
| YAML | 6–8 UTF-8 bytes, one required integer property |
| CSV | 3–5 UTF-8 bytes, one positional integer column with CRLF |
| Cap’n Proto | 32 bytes, one-segment unpacked frame carrying an int64 ID and a null payload pointer |

To regenerate the table from the original counters, run `python3 tools/bench/plan_metrics.py table --rounds benchmarks/results/static-plan-matrix-20261130/rounds.csv`.

Native binary SHA-256: `cc069018bbc02a51a99b541f38187f6471a2d42428014bcb21d8aca224b46c8c`. [Reproduction and workload definitions](../../../docs/BENCHMARKS.md#build-time-plan-matrix)

## CPU simulation

Linux amd64 Native Image with guest compilation disabled. Each named region executes 2,048 row operations. Counts include entry to and return from the read root. Valgrind 3.24.0 ran inside the repository’s Debian amd64 container.

| Format | Decode + read, instructions/row | Retained read, instructions/row |
| --- | ---: | ---: |
| JSON | 2,972.2 | 456.9 |
| Protobuf | 4,846.3 | 496.9 |
| rkyv | 701.6 | 314.4 |
| Bebop | 1,105.7 | 458.9 |
| YAML | 14,696.1 | 456.9 |
| CSV | 2,719.4 | 421.9 |
| Cap’n Proto | 1,211.5 | 518.7 |

Each compressed Callgrind profile contains the measured region. The totals report records the Linux executable digest, container image ID and checksums. [Instruction totals](callgrind/counts.json) · [Profiles](callgrind/)

## Regenerate the README cards

From the repository root, use the [release plotting environment](../../../docs/COMPARISON_BENCHMARKS.md#release-0110-benchmark-cards) to render both themes from this capture.

```sh
build/plot-venv/bin/python benchmarks/results/static-plan-matrix-20261130/render_cards.py
```
