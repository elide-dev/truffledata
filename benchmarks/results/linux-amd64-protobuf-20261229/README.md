# Linux amd64 protobuf, December 29, 2026

[The post-rebase measurements](rebased/) cover the rebuilt images on
`10b77eec`, including the last 16-byte ASCII comparison. The
[revision map](rebased/commits.tsv) connects earlier evidence to the
rebased branch.

[The RSS follow-up](rss/) measures the short repeated-field decoder
at `306248ff` on two disk files and two independent tmpfs copies.
Wall time and instructions won 608/608 comparisons each. The one
RSS miss in 608 comparisons was a 308 KiB gap for short ASCII after
a fresh transfer. The [paired decoder trial](compact-pair/) measures
the code change separately from file placement.

## Original disk comparison

**19 of 19 groups won on paired medians** for wall time, user-mode
instructions and peak RSS. The final image won every wall-time and
instruction comparison against every control. Six higher RSS
readings left [14 groups with wins in all eight forks](text/winners.tsv).
The same reader had to win all three metrics.

| Capture | Wall time | Instructions | Peak RSS | All metrics, all forks |
|---|---:|---:|---:|---:|
| [Baseline](base/scoreboard.tsv) at `606fdcf2` | 152/152 | 144/152 | 148/152 | 14/19 |
| [Tag and length reads](tag/scoreboard.tsv) at `a8bf932b` | 151/152 | 152/152 | 148/152 | 16/19 |
| [Text decoding](text/scoreboard.tsv) at `83f349a6` | 152/152 | 152/152 | 146/152 | 14/19 |

The [manifest](text/manifest.json) uses exactly the reader choices,
work counts and rivals from the [ARM64 confirmation](../arm64-protobuf-close-20261229/).
These are distributions of `google.protobuf.Type`. The generated static
plan handles ordinary decode. The owning slab handles large decode
on prepared native input, compared with stock heap input. The 16
consumption cases use public typed getters and one host call per row.
These results require choosing those APIs and generating contracts.
They do not generalize to arbitrary guest interop or all schemas.

## Confirmation against controls

The table shows process medians in TruffleData / protobuf-java order.
Plan opening compares build-time binding with TruffleData runtime
binding, including one decode and read. The last column gives the
largest ratio across all metrics, rivals and forks including the
additional stock interop control on retained reads. Values below one
win the strict comparison. [Raw process records](text/samples.jsonl.gz)
preserve each observation. The scoreboard uses medians of paired ratios.

| Group | Reader | ns | Instructions | Peak MiB | Worst ratio |
|---|---|---:|---:|---:|---:|
| `full-plan-open` | `generated-static` | 882.64 / 9,707.40 | 16,530 / 187,316 | 39.81 / 94.23 | 0.4275 |
| `full-decode` | `generated-static` | 475.63 / 617.04 | 12,278 / 13,071 | 76.81 / 78.86 | 0.9921 |
| `full-resident` | `generated-host` | 494.80 / 656.74 | 12,705 / 14,050 | 101.39 / 102.10 | 1.0003 |
| `full-heap` | `generated-host` | 494.24 / 656.05 | 12,706 / 14,050 | 101.37 / 101.93 | 1.0058 |
| `full-interpret` | `generated-host` | 14.35 / 36.34 | 430 / 980 | 28.91 / 30.52 | 0.9703 |
| `full-peak` | `generated-host` | 14.20 / 35.54 | 431 / 981 | 53.13 / 54.24 | 1.0094 |
| `sparse-resident` | `generated-host` | 484.16 / 627.52 | 12,433 / 13,214 | 101.65 / 102.54 | 0.9985 |
| `sparse-heap` | `generated-host` | 486.37 / 630.12 | 12,434 / 13,215 | 101.67 / 102.49 | 1.0041 |
| `holdout-resident` | `generated-host` | 1,603 / 2,017 | 43,071 / 45,736 | 102.74 / 104.99 | 0.9862 |
| `holdout-sparse-resident` | `generated-host` | 1,587 / 1,930 | 42,391 / 43,481 | 102.56 / 107.69 | 0.9752 |
| `large-decode` | `slab` | 75,220 / 182,752 | 1,669,171 / 4,133,137 | 87.34 / 104.02 | 0.8639 |
| `large-resident` | `generated-host` | 149,531 / 198,878 | 4,099,639 / 4,397,023 | 115.65 / 121.89 | 0.9746 |
| `text-ascii-16-resident` | `generated-host` | 208.70 / 249.02 | 4,610 / 5,156 | 100.42 / 101.20 | 0.9949 |
| `text-ascii-256-resident` | `generated-host` | 305.26 / 350.91 | 6,127 / 6,679 | 101.89 / 102.38 | 1.0021 |
| `text-ascii-4096-resident` | `generated-host` | 1,187 / 1,394 | 29,932 / 30,729 | 107.95 / 109.20 | 0.9927 |
| `text-utf8-16-resident` | `generated-host` | 226.17 / 266.78 | 5,304 / 5,858 | 100.49 / 102.31 | 0.9874 |
| `text-utf8-256-resident` | `generated-host` | 284.74 / 563.14 | 6,469 / 14,470 | 101.82 / 111.49 | 0.9205 |
| `text-utf8-4096-resident` | `generated-host` | 585.67 / 4,854.92 | 9,411 / 147,817 | 107.79 / 124.36 | 0.8702 |
| `text-varied-4096-resident` | `generated-host` | 3,073 / 4,851 | 105,067 / 147,817 | 111.30 / 124.07 | 0.9083 |

Across individual forks, the narrowest wall-time lead was 11.42%
on 256-byte ASCII and the narrowest instruction lead was 2.48%
on sparse holdout. Build-time binding used 9.09% of runtime
binding's wall time, 8.82% of the instructions and 42.17% of the
peak RSS by paired medians.

The final RSS losses against stock were 36 KiB on `full-resident`,
600 KiB on `full-heap`, 516 KiB on `full-peak`, 424 and 140 KiB
on `sparse-heap`, and 220 KiB on `text-ascii-256-resident`. The
smallest paired median RSS lead was 0.33% on 256-byte ASCII.
Those margins may change across machines and runs.

In the preceding tag image, four higher RSS readings occurred in
`full-resident` and `text-utf8-256-resident`, two each. The largest
was 3.93% above stock. One 4 KiB ASCII timing exceeded stock by 0.018%.

## Closing the sparse holdout instruction gap

The baseline lost on sparse holdout instructions in all eight forks.
The diagnostic profile attributed 58 of 572 samples to `varint()`
and 33 to `tag()`. Disassembly showed both `tag()` and `length()`
calling the separately emitted varint reader. They now read the first
byte locally and call the shared continuation loop only when needed.
The cursor still checks the current message boundary, overflow, tag
range, wire type and length. Nonminimal encodings still invalidate
encoded size reuse.

[Eight paired forks](pair/scoreboard.tsv) compared each of ten
readers with itself in the baseline image. The [production diff](pair/source.patch.gz)
reduced instructions in all 80 pairs. Sparse holdout fell from
43,832 to 42,452 instructions per message and paired time fell
6.1%. Full decode time fell 7.1% and large resident time fell
10.5%. Time improved on eight paired medians. It rose 1.25%
on 256-byte Unicode and 0.57% on 4 KiB varied Unicode.
Four RSS medians rose, most on full decode at 0.95%. The 38
allocation probes reported identical Java bytes per row in the
baseline and tag images.

## ASCII and repeated Unicode

In the tag image, string construction and ASCII detection accounted
for 419 of 514 application samples for the 4 KiB ASCII field.
The 256-byte Unicode case spent 332 of 543 samples in the UTF-8
constructor and UTF-16 decoder. The [second change](text-pair/source.patch.gz)
reuses the budget validator's word scan to detect complete ASCII
fields of at least 128 bytes and copy them into owned Java strings.
It also lets the existing repeated-block decoder handle non-ASCII
prefixes at that size. Repetition requires a full byte comparison and
strict validation. The 512-byte lower bound on bulk conversion of
varied text and the exact pre-allocation check for tight budgets are
unchanged. This repeated Unicode workload uses an eight-byte block.
The Unicode improvement is specific to repeating content. The
[allocation probe](text/allocations.json.gz) fell from 1,518.5
to 806.5 Java bytes per row on that 256-byte case. The other
37 allocation medians were unchanged. String construction still
accounted for 360 of 499 samples on 4 KiB ASCII.

[The original pairs](text-pair/scoreboard.tsv) and
[a control with fresh copies of both executables](mapped/scoreboard.tsv)
showed similar timing results for the two targets in all 16 pairs.
Wall time fell 11.46% and 11.52% for 4 KiB ASCII and 46.28%
and 45.57% for repeated 256-byte Unicode. The respective instruction
reductions were 0.98% and 53.68%. Small regressions remained.
Full decode took 1.45% and 0.85% longer. Repeated 4 KiB Unicode
took 1.33% and 2.40% longer and used 0.16% more instructions.
The Linux changes have yet to be measured on Apple silicon.

### Why the file mapping matters for RSS

In the original trial, full resident RSS increased 13.85%, even though
the entire score binary grew by just 16 bytes. To investigate,
[48 additional probes](mapped/mapping.jsonl.gz) rotated four
processes on three inputs, using the original executables and
byte-identical copies written to new files. Each cell below gives the
median of four full resident processes measured at loop exit, in MiB.

| Image | File-backed | Anonymous | High-water mark |
|---|---:|---:|---:|
| Tag original | 38.06 | 49.51 | 89.28 |
| Tag copy | 49.78 | 48.72 | 100.84 |
| Text original | 50.35 | 48.55 | 101.44 |
| Text copy | 50.23 | 48.55 | 101.36 |

The older image alone changed by 11.72 MiB of file-backed pages
between copies. Its anonymous memory was identical at warmup.
We cannot attribute the raw RSS difference to the decoder. With
both fresh copies, paired full resident RSS rose 0.34%, ASCII 4 KiB
rose 1.01% and repeated 256-byte Unicode fell 7.78%. Eight of the ten
paired RSS medians rose in that control. The stock comparisons use
the **same executable file** for all readers and preserve every
original measurement.

## Diagnostic coverage

[Coverage by reader](profile-coverage.tsv) includes every control.
Each complete capture has 40 perf and JFR recordings, plus two separate
nonmultiplexed counter passes per reader for branches and caches.
RSS snapshots use the scored binary paused at both boundaries.
Allocation and compilation probes cover the 38 non-opening readers.
These diagnostics run separately from scores.

| Capture | Application samples | Unresolved leaves | Kernel samples | JFR execution samples |
|---|---:|---:|---:|---:|
| [Baseline](base/profiles.json.gz) | 25,540 | 0 | 60 | 3,506 |
| [Tag reads](tag/profiles.json.gz) | 22,002 | 0 | 51 | 3,109 |
| [Text decoding](text/profiles.json.gz) | 22,060 | 0 | 60 | 3,117 |

Perf requests user call chains and reports kernel samples separately.
The profiles include injected Truffle symbols. Each compiled workload
requires a sampled guest frame. The baseline ASCII 4 KiB generated
reader needed a longer recording to see the guest. Its first recording
is preserved under `missing-guest/`. The longer run saw 49 guest frames.
No scores were retried. The local archive includes perf data, injected
data, stack reports, JFR recordings, native memory reports and
disassembly. The compressed JSON files here retain the measurements,
hot leaves and raw file hashes.

Both production changes passed all seven Bazel test targets, including
allocation, compiled graph, JIT matrix, protobuf runtime, core correctness,
consumer smoke and benchmark tooling. The tag and text score binaries each passed
the 189-case native smoke check.
The new regression tests cover malformed and overlong varints, region
boundaries, text alignment, malformed tails and input ownership.

## Reproducing the measurements

All runs used the same AMD Ryzen Threadripper PRO 9965WX, Linux
7.0.0-56-generic and perf 7.0.14. Linux builds ran on BuildBuddy.
The measuring machine ran one process at a time pinned to logical CPU
12 with the performance governor. CPU 36 is its SMT sibling. The
`idle.txt.gz` and `coupling.txt.gz` files contain the preflight and
in-run mpstat records. The sibling was idle in all 39 two-second
samples of the final comparison. This was a shared host without
an exclusive CPU reservation.

The portable GraalVM CE 25.7.0-elide.16 Native Images used optimization
level 2, `-march=compatibility`, Serial GC, `-Xmx1g` and no PGO. See
[build and profile commands](../../../docs/BENCHMARKS.md#profiling-a-close-comparison).
Stage `truffledata-consumer` and `consumer-fixed-profile` in `images/`.
Supply the build revision in `REVISION`, place GraalVM's `jfr` on PATH
and run from the staged tree using fresh output directories.

```sh
python3 tools/bench/fixed_work.py --cpu 12 --images images --revision "$(cat REVISION)" \
  --perf /opt/elide-perf/perf --protobuf-confirmation --forks 8 --output runs/main
python3 tools/bench/fixed_profile.py --scores runs/main --images images --all-cells \
  --perf /opt/elide-perf/perf --rss-only --output profiles/rss
python3 tools/bench/fixed_profile.py --scores runs/main --images images --all-cells \
  --perf /opt/elide-perf/perf --output profiles/final
```

Every [workload](../../comparison/CONSUMER.md) checks the count and
checksum. Eight fresh processes per reader rotate and reverse order.
The timed loop includes GC. FIFO acknowledgements gate user-mode retired
instructions around the loop. Apple silicon uses task-wide counts, so
compare ratios within each host. GNU time measures peak RSS for the
whole process including startup, warmup, compilation and shutdown.
A fork counts as a win only when the selected reader beats every
control in that fork. Each group contributes eight comparisons per metric.

[Verify the evidence](verify.py) from the checkout or unpacked profile
archive with Python 3.11 or newer.

```sh
python3 benchmarks/results/linux-amd64-protobuf-20261229/verify.py
```

The verifier checks the ARM64 workload definitions, commands, rotated
order, counter output, summary statistics, score hashes and diagnostic
coverage. With the raw archive present it also checks individual file
hashes. The score image and diagnostic image have distinct digests.
The paired trials record each uncommitted production diff and its hash.
Each adopted trial and its subsequent confirmation use identical score
binary bytes. Unpacking the optional images archive in the same
directory enables checks of both binaries for all three captures.

For a paired trial, stage the previous completed capture and the new
score image in sibling directories (`base`, `tag`, `text`). Run
[pair.py](pair.py) from `tag` and [text-pair.py](text-pair.py) from
`text`, with their staged `tools/bench` and trial revision files.
For the file comparison run [mapping.py](mapping.py) from the parent,
then [mapped.py](mapped.py) from `text`. The [allocation replay](allocation.py)
runs from each capture directory after scoring. These scripts record
the original host layout, CPU and perf path.
