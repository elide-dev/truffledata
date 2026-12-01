# Build-time plan rows in the README comparison suites

This capture uses the fixtures and measurement drivers that produce the JSON, Protobuf, CSV and YAML README cards. Each applicable panel includes a build-time plan and controls measured from the same image on the same logical CPU. The worker executes all suites sequentially. JSON, CSV and YAML pool two interleaved groups of three fresh processes using the same image. Protobuf uses three fresh processes per metric. Whiskers span the process medians.

| Format | Matched work |
| --- | --- |
| JSON | On the mixed fixture, the tape, runtime plan and build-time plan execute the same ten named interop reads on the same 32 documents. The three-field fixture also compares the two plans with the Gson streaming decoder. The coordinate-ring fixture needs arrays of arrays, which the current typed plan schema cannot represent. |
| Protobuf | Both generated-message rows use the same `ComparisonContracts` decoder, wire bytes, depth and byte limits, and guest read root. The build-time row embeds the descriptor-free `google.protobuf.Type` plan. Stock, slab and session retain their existing ownership contracts. |
| CSV | Both typed batch rows use the same RFC 4180 format, mixed-column schema, native structural index and typed checksum at 1 MiB and 128 MiB. The string panels continue to measure materializing every field as a string. |
| YAML | Both typed plan rows parse the same 1,000 block or flow records and consume the same nested fields. The build-time layout binds to the session before timing. |

Plan creation and binding happen before the timed region in these existing workloads. The measurements show what a retained plan changes during decoding or reading. The separate [JSON plan lifetime measurements](../json-scalar-plans/README.md) include opening a new plan for each record. [Seven-format CPU, wall-time and allocation evidence](../static-plan-matrix-20261130/README.md)

The capture used commit `d4587eb6` on November 30, 2026. The four native smoke tests and Gazelle drift passed with the capture. [Build and benchmark run](https://app.buildbuddy.io/invocation/414b32fe-5186-459d-8621-ba928f13001b) · [Per-cell values and process ranges](../../../docs/images/bench-plans-20261130/cards.md) · [Hashes](../../../docs/images/bench-plans-20261130/manifest.json)

## Reproduce

Run the manual benchmark target on Linux amd64 and collect its output from the Bazel test logs.

```sh
bazelisk test --test_env=TRUFFLEDATA_BENCH_REVISION="$(git rev-parse --short HEAD)" //benchmarks/comparison:readme_cards
build/plot-venv/bin/python tools/bench/plot_cards.py collect \
  bazel-testlogs/benchmarks/comparison/readme_cards/test.outputs benchmarks/results/bench-plans-20261130
SOURCE_DATE_EPOCH=1795996800 build/plot-venv/bin/python tools/bench/plot_cards.py render \
  benchmarks/results/bench-plans-20261130 docs/images/bench-plans-20261130 \
  --shared-worker --label development --revision d4587eb6 --measured 2026-11-30 \
  --invocation 414b32fe-5186-459d-8621-ba928f13001b
```
