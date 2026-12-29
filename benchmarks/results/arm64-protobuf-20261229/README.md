# Protobuf on Apple silicon, December 29, 2026

The [follow-up](../arm64-protobuf-close-20261229/) covers the remaining
varied Unicode case and the effect of a mid-run slowdown on peak RSS.

With a reader selected in advance per workload, TruffleData beat all
controls on elapsed time, instructions and peak RSS in **19 of 19
groups by paired medians**. **18 of 19** passed the stricter test
of winning every metric in every one of eight paired forks. The
[confirmation](matched/winners.tsv) covers the 18 original groups and
one new nonrepeating text control. The [original baseline](base/scoreboard.tsv)
had five strict wins on the original 18 groups.

This compares one schema and one ARM64 host. The configuration uses
the build-time generated plan and owned records for ordinary decode,
the owning native slab on prepared native input for large decode, and
a schema-specific generated host reader on every consumption group.
Regenerate existing contracts and choose their typed accessors to use
that read path. Generic guest reads are covered separately in the
[full matrix](finish/summary.json.gz).

## Confirmation with matched setup

The [320 process records](matched/samples.jsonl.gz) use the same work
counts and checksums as the first full matrix. Both generated host and
stock readers use the same prebuilt wire inputs and fixture plan.
The [manifest](matched/manifest.json) lists every candidate and control.
These are process medians in **TruffleData / protobuf-java** order,
with time and instructions per message. For `full-plan-open` the
comparison is **build-time / runtime** TruffleData binding and one
decode and read. Retained reads also compete against stock host interop.
The final column gives the largest observed TruffleData/control ratio
over all rivals, metrics and forks. Values below one pass the strict test.

| Group | Reader | ns | Instructions | Peak MiB | Worst ratio |
|---|---|---:|---:|---:|---:|
| `full-plan-open` | `generated-static` | 574.18 / 7,635.43 | 18,828 / 207,276 | 27.20 / 81.47 | 0.3343 |
| `full-decode` | `generated-static` | 422.32 / 465.33 | 13,728 / 14,892 | 66.51 / 81.73 | 0.9220 |
| `full-resident` | `generated-host` | 434.46 / 500.61 | 14,140 / 16,039 | 79.94 / 92.31 | 0.8818 |
| `full-heap` | `generated-host` | 435.90 / 501.93 | 14,141 / 16,041 | 79.70 / 92.33 | 0.8817 |
| `full-interpret` | `generated-host` | 12.11 / 30.26 | 426 / 1,166 | 16.53 / 17.18 | 0.9645 |
| `full-peak` | `generated-host` | 12.18 / 30.12 | 430 / 1,170 | 31.61 / 32.21 | 0.9830 |
| `sparse-resident` | `generated-host` | 428.47 / 472.36 | 13,879 / 15,043 | 80.44 / 96.05 | 0.9227 |
| `sparse-heap` | `generated-host` | 427.13 / 473.22 | 13,881 / 15,044 | 80.45 / 95.81 | 0.9228 |
| `holdout-resident` | `generated-host` | 1,434 / 1,533 | 44,873 / 48,485 | 84.82 / 97.57 | 0.9468 |
| `holdout-sparse-resident` | `generated-host` | 1,408 / 1,444 | 44,223 / 45,848 | 85.78 / 101.34 | 0.9833 |
| `large-decode` | `slab` | 46,907 / 119,196 | 1,516,365 / 4,303,846 | 108.11 / 110.73 | 0.9917 |
| `large-resident` | `generated-host` | 122,102 / 128,578 | 4,375,363 / 4,688,287 | 97.25 / 121.73 | 0.9666 |
| `text-ascii-16-resident` | `generated-host` | 161.59 / 183.65 | 5,216 / 5,915 | 78.25 / 78.59 | 0.9958 |
| `text-ascii-256-resident` | `generated-host` | 168.28 / 188.73 | 5,392 / 6,062 | 79.30 / 79.65 | 0.9961 |
| `text-ascii-4096-resident` | `generated-host` | 287.93 / 312.32 | 7,382 / 8,042 | 85.44 / 86.44 | 0.9890 |
| `text-utf8-16-resident` | `generated-host` | 177.27 / 200.04 | 5,819 / 6,530 | 78.19 / 79.67 | 0.9820 |
| `text-utf8-256-resident` | `generated-host` | 325.16 / 346.18 | 11,281 / 11,939 | 89.85 / 90.18 | 0.9967 |
| `text-utf8-4096-resident` | `generated-host` | 398.88 / 2,807.62 | 10,068 / 97,187 | 85.49 / 137.16 | 0.6238 |
| `text-varied-4096-resident` | `generated-host` | 2,754 / 2,821 | 96,753 / 97,185 | 136.85 / 137.20 | 1.0016 |

**All 18 original groups passed every pair.** The lone overlap occurred
on the new nonrepeating Unicode field. Time favored the generated host
reader in six pairs and stock by 0.16% in the other two. The preceding
[six-pair fixture check](prepared/summary.json.gz) split three each.
Treat time on this input as unresolved. The 7× time improvement on
repeated text is specific to repeated data.

Against the strongest control per fork, time favored the selected reader
in 150 of 152 comparisons, instructions in 152 and RSS in 152. All 320
processes reported their entire measured instruction count on performance
cores. No fork was dropped. The tightest RSS margins are a few hundred
KiB. Peak RSS includes compiler and fixture effects. The [summary with
all rivals](matched/summary.json.gz) preserves the individual ranges.

The code used for confirmation is `bd2f62fe`. The ordinary decoder and
guest clients use the same Java changes as the full matrix, with a
faster rejection check for nonrepeating long fields. The setup changes
below matter for RSS. The confirmation keeps the full matrix's work
counts and all competitors, with one preselected TruffleData reader per
group. Its 40 combinations are a subset of the 130 in the first matrix.

## What changed after the full matrix

The [first full matrix](finish/winners.tsv) showed a sweep on the 18
original groups. It used the existing fixture, which built a redundant
TruffleData plan at runtime for protobuf-java. It also exposed an issue
on the added mixed-text control. Neither result is sufficient on its own.

* The repeated 4 KiB Unicode field took 398 ns with generated host
  getters, compared with 2,885 ns for stock. The [nonrepeating
  control](finish/summary.json.gz) used different scalars of the same
  widths within each row. This time the readings were 2,892 and 2,922
  ns. One pair reversed order. TruffleData used **more** instructions
  (97,374 vs 97,259). Searching 64 possible block sizes was expensive
  when none matched.
* The new check tests eight possible starting bytes at once. If no byte
  equals the opening byte, it can rule out all eight block sizes. A hit
  still requires an exact shifted comparison and strict validation.
* Several RSS leads were less than 0.5 MiB. Runtime binding outside
  the timed region affects lifetime memory. For the [setup
  control](guard/summary.json.gz), the stock paths now reuse the image
  plan for fixture initialization, just like the generated host reader.
  Both still construct the same native plan and input fixtures. Both
  stock paths still parse with protobuf-java. The `-before` controls in
  that run use the earlier full matrix image. This exposed a 32 KiB
  median disadvantage on both retained reads. In the same screen the
  prefix filter reduced the nonrepeating case from 97,370 to 96,736
  instructions. The two builds also had different timings for the
  unchanged stock decoder, so the entire time difference cannot be
  attributed to the filter.
* An [alternative host call](inline/summary.json.gz) moved the checked
  message cast across the row boundary. It saved eight instructions per
  retained read but increased peak RSS from 32.73 to 37.20 MiB. It was
  dropped.
* The previous fixture constructed and serialized 32 protobuf-java
  messages in each process. That made every reader pay for stock builder
  setup, including class initialization. The [wire corpus
  experiment](prepared/summary.json.gz) moved that work into the Native
  Image build for all readers. Only wire bytes and independent checksums
  are retained. Each process clones the bytes into ordinary heap arrays,
  prepares native input and decodes normally. The image smoke recreates
  the inputs through protobuf-java at runtime and compares all bytes
  and checksums. Both this trial and the dropped host call use the
  matched-plan, runtime-fixture image from `guard` for their `-before`
  samples. At peak the generated host reader went from 32.74 to
  31.63 MiB, and stock from 32.69 to 32.19 MiB. On interpreted reads
  they fell from 17.48 to 16.53 MiB and 17.43 to 17.17 MiB respectively.
  These are fixture effects. Allocation per row on full heap input
  had already dropped from 1,608.5 to 1,072 Java bytes with the
  generated decoder, compared with 1,559.5 for stock. See the
  [baseline](base/memory.json.gz) and [first full
  matrix](finish/memory.json.gz) allocation controls.

## Which reader wins matters

In the first matrix, using only the existing shared readers and decode
paths gave strict wins on eight groups, including plan opening and both
decodes. The typed guest added four more groups. Adding the typed host
reader covered another six. The generated accessors are public. The
typed consumers in this experiment are specific to the schema, and
applications using the shared guest API still pay its dispatch cost.

On the retained peak read the shared generated reader used 15.0 ns,
567 instructions and 48.9 MiB. The typed guest used 11.6 ns, 414
instructions and 43.9 MiB. The typed host used 12.2 ns, 430 instructions
and 32.9 MiB. The respective RSS values include compiling different
guest code. Only the outer call target compiles with host getters.
Both host implementations make a call per row.

The owning slab can take advantage of a prepared native input on large
decode. The borrowed `slab-session` was even faster at 40.6 µs, 1.46 million
instructions and 48.0 MiB, with its usual lifetime constraints. The
ordinary generated decoder took 119.2 µs against 118.0 µs for stock
on large decode. A single generated Java decoder therefore does not
cover all groups. The two heap groups always start with byte arrays.

## Decoder and reader experiments

Starting from [the follow-up stack](../arm64-followup-20261229/) at
`339398c3`, the [baseline](base/scoreboard.tsv) had five groups where one
TruffleData reader beat every rival on all three metrics in every pair.
Borrowed sessions won both decode and sparse resident groups. The owning
slab also won both decode groups and the sparse holdout. Build-time
binding beat runtime binding on the plan-open case.

* **Compilation.** In the original full read, a null-check speculation
  involving `DataArray` storage invalidated the compiled root twice. The
  [first change](fast/summary.json.gz) tested the object-array branch
  first. The generated shared reader compiled twice and peak RSS fell
  from 77.8 to 59.9 MiB. Checking non-null before the two storage cases
  allowed the [next version](direct/summary.json.gz) to compile once.
  Retained reads measured 15.35 ns, 567 instructions and 48.87 MiB
  versus 16.45 ns, 635 instructions and 77.81 MiB. Byte arrays still
  expose unsigned values.
* **Generated records.** The generator now uses local variables for small
  complete messages and constructs repeated message elements directly.
  It leaves singular children in merge storage and keeps the conservative
  path for graph components with maps, required fields or nonempty payload
  defaults. Eligible graphs already charge every retained byte and cell
  to the cumulative parser limits. They avoid a second accounting pass.
  Regeneration is required. In four pairs, the same shared reader on full
  heap input went from 548.13 to 437.21 ns, 18,109 to 14,297 instructions
  and 132.16 to 95.93 MiB. The [remaining cases](wide/summary.json.gz)
  include large and sparse inputs. These pairs measure the stack together.
* **Typed consumption.** The [schema-specific guest](direct/summary.json.gz)
  reads public generated getters and keeps the tier check inside its
  audit. The [host control](host/summary.json.gz) uses the same getters
  with one boundary per row, just like stock. These are explicit client
  choices. A general-purpose interop consumer still uses the shared
  reader. A plan on its own does not turn generic reads into typed reads.
* **Strings.** When the byte budget covers the worst-case UTF-16 length,
  decoding can validate as it goes. The short Java path rechecks the
  original bytes on U+FFFD, which distinguishes a literal replacement
  character from a damaged field. A tight budget requires an exact count
  before allocation. The [Buffa SIMD trial](bulk/summary.json.gz) used a
  pinned input and an exclusively leased output buffer. Its [allocation
  control](bulk/memory.json.gz) fell from 16,878.5 to 6,678.5 Java bytes
  per 4 KiB mixed row. It took more time and instructions, so it was
  removed. Its native acceptance run was stopped when the trial was
  dropped.

  A second [word-at-a-time Java decoder](word/summary.json.gz) also
  reduced RSS, from 137.27 to 120.55 MiB. It lost on time
  (3,252 vs 2,612 ns) and instructions (124,898 vs 96,518) and was removed.
* **Repetitions.** The [repeated-block change](repeat/summary.json.gz)
  compared all bytes in shifted ranges, validated one complete block and
  used `String.repeat`. The typed host read of the mixed 4 KiB field
  fell from 2,595 to 396 ns, 96,519 to 10,006 instructions and 137.30
  to 86.23 MiB. [Java allocation](repeat/memory.json.gz) fell from
  16,878.5 to 4,646.5 bytes per row. The ASCII control rose slightly
  from 288 to 290 ns, 7,357 to 7,384 instructions and 85.88 to 86.22 MiB.
  This optimization applies only to long fields containing a repeated
  short block, with non-ASCII in the first eight bytes. On any mismatch
  it falls back to ordinary decoding. It never reuses earlier inputs.

## How to read the measurements

The [Apple silicon workflow](../../../docs/BENCHMARKS.md#apple-silicon-companion)
uses the same 32 varied `google.protobuf.Type` messages per batch as the
[consumer experiment](../../comparison/CONSUMER.md). Plan opening uses one
message per iteration. The ordinary, holdout, large and text distributions
all use this schema. Text sizes describe a single field and resident time
includes reading that field. A sparse read still checks the selected values
and repeated counts. Each result is checked against an independent checksum.
Native Image scores use GraalVM CE 25.7.0-elide.16, compatibility ISA,
`-O2`, a 1 GiB heap limit, serial GC and no PGO. Builds ran on a separate
development Mac. The 96 GiB Apple M5 Ultra measurement host ran macOS 27.3.1.
GitHub Actions and BuildBuddy were taken offline during captures.

The clock and Darwin instruction counter bracket the fixed amount of work.
Instructions include system work and a small control cost. Peak RSS covers
the entire process, including fixture initialization, warmup and compilation.
Both readers share a binary and prepare native fixtures. Static and runtime
plans incur different setup costs. Sub-MiB gaps are small and should be
rechecked on other machines. No core was pinned. These measurements apply
to this host, this toolchain and these inputs.

Across all screens, the full matrix and confirmation there are 2,844
scores. Six process records reported under 99% of measured instructions
on performance cores. One was the first build-time plan fork in `base`
(81.5%). The others were the first interpreted host reads in `guard`,
`inline` and `prepared`, including the corresponding `-before` arms in
the latter two. None occurred in `finish` or `matched`.

The [ratios](ratios.tsv) report process medians and within-fork ratios with
their full observed ranges. The biggest median ratio and the biggest
individual ratio need not belong to the same rival. The four-pair screens
used separate captures for different candidates. The long-string trials
used six pairs. In the initial screens a `-before` reader uses the
original image. In `bulk`, `word` and `repeat` it uses the typed Java
image from `host`. In `guard`, `inline` and `prepared` both TruffleData
and stock are paired with their own earlier versions. Read those trial
ratios against the same engine with the `-before` suffix. Trial
directories contain the exact score binaries' hashes and raw rows.
Source patches are relative to the revision before the plus sign in the
manifest, whose suffix hashes the uncompressed patch. When a driver
differs from the checked-in one its exact bytes accompany the capture.

## What the profiles show

[Coverage](profile-coverage.tsv) includes a replay of every scored
combination in the [full matrix](finish/profiles.json.gz) and the
[confirmation](matched/profiles.json.gz). Across these 170 separate
processes, `sample` recorded 129,768 main-thread samples.
34 leaves were unresolved. 5,423 mapped to
compiled Truffle roots by matching PCs against addresses in that
process's log. Inlined guest methods and source lines can be missing.
Each flight recording contains execution samples and native memory
peak events. The [memory controls](matched/memory.json.gz) run
separately with default and 16 MiB young generations. Diagnostic
times, allocations and RSS never enter the scores.

* The full heap reader spent 130 of 763
  main-thread samples in varint decoding. The generated field decoder
  accounted for another 81 of 763.
* On large decode, 587 of 749 samples
  were in the native slab decoder's main loop.
* For nonrepeating long Unicode fields, the JDK UTF-8 to UTF-16 loop
  accounted for 583 of 752 samples
  for generated host reads and 557 of 748 for stock.
  This shared cost helps explain why wall time is so close. On the
  periodic field the generated path instead spent
  145 of 759 in `String.repeat`.

The local `build/goal/protobuf-evidence.zip` includes the raw flight
recordings, stack samples, native memory and compilation logs, and
validation transcripts. The compressed reports here retain event counts,
top leaves and hashes for verification.

## Verification and reproduction

The [score verifier](verify.py) checks the exact command, checksum,
operation count, engine and pairing order for each process. It recomputes
the summaries, scoreboards and winners and checks the recorded driver
and patch digests. With the local evidence archive unpacked it also
checks the raw JFR, sample and process log digests. Run it at this
revision with Python 3.9 or newer.

```sh
python3 benchmarks/results/arm64-protobuf-20261229/verify.py
```

To run every reader in the current matrix, follow the [Apple silicon
setup](../../../docs/BENCHMARKS.md#apple-silicon-companion) and use
`run_apple_bench --suite protobuf --forks 8 --output runs/protobuf-all`.
The smaller [confirmation driver](matched/darwin_work.py.gz) restricts
the candidates before measurement. To reproduce that selection, unpack
it alongside the original driver in the staged copy of `tools/bench/`
and run it with the same arguments in a fresh directory. It keeps all
rivals, the work sizes and checksums unchanged. For the full set of
diagnostic replays pass one `--cell group=reader,reader` argument to
`darwin_profile.py` per group, naming every candidate and rival in that
run's manifest.

The allocation and compilation checks, JIT matrix, ordinary correctness
tests, protobuf runtime tests, consumer smoke and benchmark driver tests
passed. The comparison image smoke covered 189 cells. A separate Java
differential test matched a strict JDK UTF-8 decoder on 397,696 slices
(88,764 valid and 308,932 malformed). The checked-in tests also cover
all Unicode scalars, literal replacement characters, corruption after
a repeated prefix, tight budgets, input ownership, repeated children
and singular-message merges.

For context, an isolated HotSpot probe on the development Mac read
only the periodic field. Its last three samples were 641, 387 and 370
ns against 4,708, 4,776 and 4,719 ns for the UTF-8 string constructor.
The discarded word decoder had recorded 2,619, 2,434 and 2,392 ns
against 3,050, 3,039 and 2,870 ns in a separate run. These noisy
synthetic observations exclude the rest of the protobuf workload.
All score and adoption decisions above use Native Image.
