# JSON plans on the README comparison fixture

The JSON comparison at `84f666c2` ran all engines in one Native Image on one pinned Linux amd64 CPU. Shard 4 interleaved six fresh processes per engine, stage and metric. Each process contributed the median of three samples. The ranges below span the six process medians. The original shard report includes the CPU model, affinity, fixture source hash, image hash and all 120 process records. [Raw report](json/shard-4.json.gz) · [Build and tests](https://app.buildbuddy.io/invocation/415ccca4-b473-498e-a82d-52c93ac31e3e)

Each engine receives the same 32 UTF-8 documents with required integer `n`, double `d` and boolean `b`. The fixture alternates property order, rotates the documents through the timed loop and checks the sum of all three fields against 35,984 per batch. Both plan engines use the same simdjson backend and the same ordinal reads. The runtime engine compiles a supplied schema and the build-time engine binds the layout carried in the image. Gson streaming parses into a Java record. Its compiled reads use that record’s getters.

| Engine and plan lifetime | Decode + read, ns/record (range) | Decode + read, Java B/record | Compiled retained read, ns/record (range) |
| --- | ---: | ---: | ---: |
| Runtime plan, reused | 213.97 (209.17–224.76) | 112 | 4.17 (4.16–4.18) |
| Build-time plan, reused | 214.15 (209.05–217.76) | 112 | 4.17 (4.16–4.19) |
| Runtime plan, opened per record | 1,048.36 (1,042.04–1,052.66) | 968 | — |
| Build-time plan, opened per record | 649.14 (646.19–652.78) | 248 | — |
| Gson streaming | 1,004.02 (994.19–1,062.77) | 11,288 | 1.27 (1.27–1.28) |

Per-record plan creation includes closing both the document and its native plan. Both paths start with available schema definitions. Reuse prepares a single plan before measurement. Retained reads start with decoded records and check that the read helper executed as compiled guest code. Java heap counters cover the measuring thread. The absolute timings come from this shared worker. The historical 0.12.0 charts used a separate dedicated host.

## Reproduce

Run the existing scalar comparison shard and copy its output before rendering the light and dark cards.

```sh
bazelisk test --test_env=JSON_PAIR_GROUPS=4 //benchmarks/comparison:json_typed_pair
gzip -nc bazel-testlogs/benchmarks/comparison/json_typed_pair/shard_5_of_9/test.outputs/json-typed-pair.json > benchmarks/results/json-scalar-plans/json/shard-4.json.gz
build/plot-venv/bin/python benchmarks/results/json-scalar-plans/render.py
```
