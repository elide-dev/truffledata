# Myna 0.31.0 vs 0.30.0 · December 29, 2026

**No consistent speedup across these nine workloads.** We compared the
same TruffleData readers with the previous and updated Myna source pins.
The [main charts](../) compare against other libraries and runtime plans.
Those leads predate the Myna update.

| Workload | Linux amd64 time | macOS arm64 time |
| --- | ---: | ---: |
| Projected JSON ingest | +4.23% | −0.25% |
| Retained JSON projection | +0.60% | +0.85% |
| JSON build-time plan opening and first use | +2.21% | −0.48% |
| Protobuf build-time plan opening and first use | +0.52% | −15.79% |
| Protobuf full message with resident input | +2.39% | +0.82% |
| Protobuf large decode into the owning slab | −0.25% | −0.47% |
| Protobuf 4 KiB ASCII | +0.34% | +0.16% |
| Protobuf 4 KiB repeated Unicode | +2.02% | −0.40% |
| Protobuf 4 KiB varied Unicode | +0.15% | −0.05% |

Numbers are median paired changes in elapsed time. Negative values mean
less time. Each case had four pairs. The [Linux](linux-amd64/scoreboard.tsv)
and [macOS](macos-arm64/scoreboard.tsv) scoreboards include ranges and both
other metrics. All median instruction changes were below 0.6% in magnitude.

On macOS every elapsed-time range crossed parity. Protobuf plan opening
was especially variable, with ratios from 0.426 to 1.001. The 4 KiB ASCII
case had nearly identical time and instruction counts on both versions.
Its loss to protobuf-java also occurs with the older Myna pin.

On Linux, projected JSON ingestion took 4.2% longer and used nearly the
same instruction count. Its apparent 19.1% peak RSS reduction was sensitive
to executable file placement. The first pairs ran the existing 0.31.0 file
beside a fresh copy of 0.30.0. A [fresh file check](linux-fresh/scoreboard.tsv)
on separate disk copies of both exact binaries still took 4.9% longer for
0.31.0. Peak RSS moved to 0.7% higher with a range crossing parity.
We draw no memory improvement conclusion from the version comparison.

## What changed

The new [Myna generator](https://github.com/elide-dev/myna/blob/976b049acd8d6cf4455ba26c37de65c3072d3ee2/src/main/java/dev/elide/myna/backend/NativeImageProperties.java)
requests `-H:CodeAlignment=64` via the bindings' `native-image.properties`.
The JSON and protobuf builds both picked it up on both hosts. This affects
the entire image, including Java methods. We compared complete images and
did not isolate the alignment setting.

- JSON [typed decode and plan construction](../../../../json/src/main/java/dev/elide/truffledata/json/JsonPlan.java)
  enter generated bindings. Retained projection reads use existing slots.
- The protobuf [generated readers](../../../comparison/ConsumerComparison.java)
  decode in Java. The [Buffa slab](../../../../protobuf-buffa/src/main/java/dev/elide/truffledata/buffa/SvmBackend.java)
  calls a generated native binding. Standalone HTTP goes directly to Rust
  and was excluded from this check.
- The [arena snapshot and sum-table API](https://github.com/elide-dev/myna/blob/976b049acd8d6cf4455ba26c37de65c3072d3ee2/docs/snapshots.md)
  requires an explicit schema and a producer for its memory layout. The
  measured readers use their existing layouts. All optional cells routes
  kept their existing defaults.

## Reproduce

Use the [same score image targets and host setup](../#capture-and-reproduction).
Build once with the 0.30.0 source pin from `5d49f209` and once with the
0.31.0 source pin from `ee3687c9`. The benchmark Java and native decoder
sources are identical. Bazel regenerates bindings from the selected source
archive. Store the binaries under `before/` and `images/`, respectively.
On macOS place the same compiled `darwin_counters` in both directories.
The driver expects Linux CPU 12 and `/opt/elide-perf/perf` on the Linux host.

Run `python3 benchmarks/results/myna-0.31.0/version-check/myna_pair.py`
from the repository root on each host. The [driver](myna_pair.py) uses the
original work counts, checksums and hardware counter gates. It selects the
same engine on both sides, labels the 0.30.0 result with `-before`, rotates
order and verifies file hashes. For the fresh file check, copy both JSON
binaries with `cp --reflink=never` into fresh directories on the same disk,
select only `json-generic-ingest` and use a new output directory. The
manifests preserve executable hashes for both comparisons.
