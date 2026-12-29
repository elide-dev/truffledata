# Typed JSON schema snapshot experiment

The mixed fixture opens a static JSON plan and decodes one document. In the
[Linux profile](../../results/myna-0.31.0/linux-amd64/json/plan-open/profiles.json.gz)
163 of 468 static plan-open samples landed in four setup functions. Reusing
an already-bound plan avoids those calls. This experiment targets the cost
when a fresh thread-confined binding is needed.

The [Myna declaration](../../../json/native/json_plan.seam) stores a closed record graph, field
contracts, UTF-8 keys, required and clean masks and 256 dispatch buckets
per record. The mixed schema takes 1,264 bytes. Row zero is the root.
The writer checks graph depth and cycles. The compatibility probe binds
its private, image-built fixture. Myna's structural checks alone cannot establish the JSON
contracts for arbitrary input. A future native consumer would have to use
bounded key loads or explicitly pad the key data for vector loads.

## Compatibility bridge

The existing C++ ABI copies the keys, validates the plan and prepares its
own dispatch tables. The arena bridge borrows the key bytes under one pin
through that call. No pin or native pointer is stored in the snapshot.
The native probe reads the result after releasing the plan in two member
orders. The JVM also checks the 64-field limit, escaped and non-ASCII keys,
collisions, nested records, shared children, depth, cycles and damaged frames.

Run the following targets from the repository root.

```sh
bazel test //benchmarks/comparison:json_arena_test
bazel build --config=local //benchmarks/comparison:json_arena_macos
bazel-bin/benchmarks/comparison/json-arena-macos
bazel-bin/benchmarks/comparison/json-arena-macos arena 131072
```

Linux amd64 uses `json_arena_svm` and `json-arena-svm`. Both platforms
have a separate `_profile` target for frame pointers, debug symbols, JFR
and native memory tracking.

## First check on Apple M5 Max

Four [paired process runs](bridge/samples.tsv) per mode on a development
Mac, 131,072 operations after 10% warmup, serial GC, 1 GiB heap cap, O2,
no PGO. Each process used the same image, fixture and typed getters. The
README comparison uses an interop reader and different hardware. Darwin
task instructions cover the measured loop and peak RSS covers the whole
process. Each change is the median of the four ratios against static.

| Mode | ns/op | Time change | Instructions change | Peak RSS change |
| --- | ---: | ---: | ---: | ---: |
| Static plan | 1,526 | — | — | — |
| Validated arena in the image | 1,904 | +23.9% | +41.5% | −18.8% |
| Validate a native pointer on each open | 2,428 | +59.8% | +64.9% | +0.04% |
| Already open, decode and read only | 458 | −70.0% | −65.6% | −43.6% |

The already-open case does less work and only measures the cost of reuse.
In [separate diagnostic replays](bridge/profiles.json), the arena field cursor
spent 50 of 853 samples retrieving its row. Per-open pointer validation
spent another 131 samples checking columns in the pointer run.
The [follow-up measurements](../../results/json-arena-20261229/)
cover the production binder, which prepares descriptor words during
image generation. The `static` control in this probe still uses the
original unmanaged descriptors. The `template` mode follows the current
production binder.
