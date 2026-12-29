# JSON plan binding on Native Image · December 29, 2026

This investigation for TruffleData 1.2.0 uses Myna 0.31.0 throughout.
Its [source tree matches the release archive](../myna-0.31.0/).
The [original snapshot probe](../../comparison/arena/) spent 41.5% more
instructions per open walking the Myna rows. Moving that work to image
generation and changing how small JSON records look up keys cut the cost.

**Decision.** Keep the one-pin template and two-byte dispatch from
`ee03063f`. They reduced static plan opening time, instructions and peak
RSS on both hosts. Preserve the additional two-plan ownership test from
the [no-pin experiment](#removing-the-last-pin).

## Opening and using a plan

The [measured baseline](../myna-0.31.0/) is `ee3687c9`. The first integrated
version, `3c5a6d36`, prepares descriptors at image build time, pins one key
array per bind and skips hash-table nodes for JSON records of up to 16 fields.
It still validates the native plan, including UTF-8, duplicates, ranges,
references and depth. A miss requires an exact name lookup. Larger records
and YAML keep their previous hash-table path.

For the mixed fixture, the shorter lookup table saved work on opening
but cost about 88 extra instructions per reused document on Linux and
72 on macOS. At `ee03063f` a two-byte key prefix distinguishes more
reordered fields. The prefix only selects a candidate, which still has
to match the complete key. Collisions and escaped spellings take the
ordinary decoder path.

[JsonArenaTemplate](../../../json/src/main/java/dev/elide/truffledata/json/JsonArenaTemplate.java)
packs only static layouts initialized at image build time, with at most
1,536 bytes of descriptors and at most 32 bytes per UTF-8 key. Each bind
copies the words to stack storage and relocates name offsets against one
pinned array. The native call copies the names before the pin is released.
Only descriptor words and key bytes survive in the image. Virtual threads,
larger plans and plans constructed at run time use the existing unmanaged
descriptor path. JVM access still uses the FFM backend.

The following changes compare `ee03063f` with `ee3687c9`. Negative is
better. Each percentage is the median of four candidate/control ratios
minus one. The medians of each side are shown separately. See
[paired.tsv](paired.tsv) for the full ranges and counters.

| Work | Host | Median ns/item before → after | Time | Instructions | Peak RSS |
| --- | --- | ---: | ---: | ---: | ---: |
| Static open + read | Linux amd64 | 1,647 → 1,317 | −19.90% | −18.00% | −17.14% |
| Static open + read | macOS arm64 | 1,512 → 1,207 | −19.51% | −20.59% | −22.71% |
| Runtime open + read | Linux amd64 | 3,222 → 3,000 | −6.95% | −5.55% | −0.15% |
| Runtime open + read | macOS arm64 | 2,869 → 2,642 | −8.38% | −8.36% | −0.04% |
| Reused projected ingest | Linux amd64 | 501.11 → 476.11 | −4.99% | −1.78% | −1.26% |
| Reused projected ingest | macOS arm64 | 453.03 → 450.54 | −2.03% | −1.76% | −0.02% |
| Reused static ingest | Linux amd64 | 884.78 → 868.09 | −1.78% | −1.12% | −0.13% |
| Reused static ingest | macOS arm64 | 706.74 → 696.73 | −0.60% | −1.14% | +0.13% |
| Retained projected read | Linux amd64 | 7.67 → 7.49 | −2.48% | ~0% | −0.48% |
| Retained projected read | macOS arm64 | 5.28 → 5.38 | +1.12% | ~0% | +0.43% |

All eight static-open pairs improved on all three metrics. Both macOS
ingest timing ranges include parity. The macOS retained read took longer
in all four pairs with essentially unchanged instructions. Its hot loop
uses an already decoded value. The runtime planner benefits from the
native index changes alone and still does more work than the static path.

### RSS control

The first Linux capture at `3c5a6d36` used an existing baseline executable
and a fresh copy of the candidate. Projected ingest showed +25.68% RSS.
When both executables were copied to fresh files, the same binary hashes
produced −0.30%. The exact cause of this difference is unresolved.
[Original](scan/linux-amd64/arena-pair/manifest.json) and
[matched copies](scan/fresh/arena-pair/manifest.json) are both included.
Later comparisons use fresh copies on both sides. The results describe
whole-process high-water marks, including image residency and warmup.

## Independent checks on the development Mac

The [four-way experiment](factorial.tsv) isolates the two changes on an
M5 Max. Each of the four forks used four separate Native Image processes,
131,072 operations per process, 10% warmup, typed getters, O2, serial GC,
a 1 GiB heap cap and no PGO. The reference at `81fbf818` uses the original
native index and conventional static bind. The compact index is from
`ff7ededb`. The experiment has its own reader and host, so the percentages
below apply only to that experiment.

| Change from reference | Median ns/op | Time | Instructions | Peak RSS |
| --- | ---: | ---: | ---: | ---: |
| Reference | 1,657 | — | — | — |
| Prepacked descriptors | 1,470 | −10.63% | −4.52% | −26.29% |
| Compact index | 1,348 | −18.45% | −21.04% | −0.20% |
| Both | 1,147 | −30.94% | −25.55% | −26.52% |

## Diagnostic replays

The [Linux profile](linux-amd64/profiles.json.gz) and
[macOS profile](macos-arm64/profiles.json.gz) use separate instrumented
images at `ee03063f`. The Linux open replay identified every leaf. Of
509 samples, 60 landed in `td_json_plan_create`, 37 in `prepare_keys`
and 20 in `JsonArenaTemplate.bind`. On macOS, 37 of 720 landed in
pinned-object cleanup, 33 in the template binder and 17 were unresolved.
Reused projected ingest had 0 unresolved leaves of 557 on Linux and 36
of 743 on macOS. Sampling shares are diagnostic. The paired measurements
use the normal optimized images without recording or stack sampling.

## Removing the last pin

At `2cdd94ca` the keys shared the bounded stack table with the descriptors.
In the four-pair comparison with `ee03063f` under `unpinned/`, static opening
took 1.41% less time on Linux and 2.19% less on macOS. Reused projected
ingest took 2.37% and 3.23% more time respectively. The separate
`combined/` comparison checked `2cdd94ca` directly against the original
`ee3687c9` binaries. Static opening improved by 21.33% and 20.07%, while
macOS projected ingest ranged from −0.64% to +2.60%.

The [confirmation](confirm/arena_pair.py) used eight pairs per case and
four times as much work per process to isolate the effect of the final
pin. These deltas compare `2cdd94ca` with `ee03063f` directly.

| Work | Host | Time | Paired time range | Instructions | Peak RSS |
| --- | --- | ---: | ---: | ---: | ---: |
| Static open + read | Linux amd64 | −1.37% | −2.14% to −0.99% | −0.82% | −0.08% |
| Static open + read | macOS arm64 | −0.80% | −4.99% to +3.86% | −0.57% | +0.12% |
| Reused projected ingest | Linux amd64 | +2.49% | +1.73% to +3.38% | ~0% | +0.18% |
| Reused projected ingest | macOS arm64 | −0.13% | −4.66% to +3.90% | ~0% | +0.06% |

On Linux, all eight pairs favored the one-pin image for reused ingest,
the normal use of a worker-bound plan. The bind occurs before this timed
loop, and the two images retire essentially the same instructions in it.
The cause of the timing difference is unresolved. Both macOS timing
ranges include parity. The incremental savings on opening did not justify
the observed Linux trade-off. The [Linux](unpinned/linux-amd64/profiles.json.gz)
and [macOS](unpinned/macos-arm64/profiles.json.gz) diagnostic summaries
are separate from the scores.

## Checking the measurements

Run `python3 benchmarks/results/json-arena-20261229/report.py --check`
from the repository root. Remove `--check` to regenerate the table.
Across eleven captures the checker verifies 424 process samples and 147
comparisons. It checks the driver and sample digests, matching binaries
between captures, diagnostic links to scored runs, workloads, checksums,
process order and per-item denominators. Manifests record the
original sample digest used by the profiles and a second digest for the
portable copy. Absolute image paths have been shortened and machine names
removed.

The [four-pair driver](arena_pair.py) uses the [fixed-work harness](../../../tools/bench/fixed_work.py)
on a Threadripper PRO 9965WX pinned to CPU 12 with sibling 36 monitored,
and the [Darwin harness](../../../tools/bench/darwin_work.py) on an M5 Ultra
with the CI and build workers drained. Each image uses the same input and
checksum. Each process warms up for 10% of its measured work. Plan opening
runs 32,768 cycles of binding, decoding one mixed document, reading via
interop and closing the result and plan. Reused ingest runs 4,096 batches
of 32 documents, including reversed key order. The retained read runs
16,384 batches of 32 reads. Each group rotates and reverses process order.
Linux uses user-mode retired instructions and macOS uses task instructions.
Compare readings within the same host and workload.

To rerun, build `//benchmarks/comparison:json_svm_v3` or
`//benchmarks/comparison:json_macos` for the two revisions following the
[platform instructions](../../../docs/BENCHMARKS.md). In a fresh working
directory put the reference image under `images/` and the candidate under
`after/`. On macOS put identical copies of `darwin_counters` in both.
Copy the driver and `tools/bench/` with its path intact, write the candidate
commit to `REVISION` and run `python3 arena_pair.py`. Check the named CPU,
sibling and perf path first on Linux. Use the [alternate driver](unpinned/arena_pair.py) for the
one-pin baseline and the [longer driver](confirm/arena_pair.py) for the
eight-pair check. Each script writes its capture to `runs/arena-pair/`.
