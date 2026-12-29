# ARM64 protobuf confirmation, December 29, 2026

**19 of 19 groups passed in all eight forks** on the Apple M5 Ultra
with a temporary power assertion. One TruffleData reader per workload
beat every control on wall time, instructions and peak RSS. That is
[152 of 152 paired wins per metric](steady/winners.tsv), with the
readers chosen before the run.

The [previous confirmation](../arm64-protobuf-20261229/) had one
unresolved case. For 4 KiB of varied Unicode, the generated reader
now takes 1,965 ns, 75,024 instructions and 103.30 MiB against
protobuf-java's 2,810 ns, 97,192 instructions and 137.34 MiB.
The new conversion path requires the Truffle module and a compatible
sequence of UTF-8 widths.

The sweep depends on measurement conditions. In a [separate complete
pass](closed/winners.tsv), the machine slowed sharply partway through.
Time and instructions still won every pair, but RSS won every pair in
only 16 groups. Both captures are included below.

## Confirmation on the full set of workloads

The [manifest](steady/manifest.json) preserves the [prior confirmation's](../arm64-protobuf-20261229/matched/manifest.json)
19 groups, work counts, controls and reader choices. Build-time binding
and ordinary decode use the generated static plan. Large decode uses
the owning native slab on prepared native input. The 16 consumption
groups use public typed getters with one host call per row. Applications
must select the corresponding reader and regenerate their contracts
to get the generated paths. This result does not extend to every
shared guest reader.

The [320 process records](steady/samples.jsonl.gz) use the same score
binary as the adopted trial at `7f6c10dc`. Each row reports process
medians in TruffleData / protobuf-java order. Plan opening instead
compares TruffleData build-time binding to runtime binding, including
one decode and read. The final column is the largest ratio over every
fork, metric and rival, including the additional stock interop reader
on retained reads. Values below one pass the strict test.

| Group | Reader | ns | Instructions | Peak MiB | Worst ratio |
|---|---|---:|---:|---:|---:|
| `full-plan-open` | `generated-static` | 579.95 / 7,707.94 | 18,854 / 207,356 | 27.33 / 81.60 | 0.3349 |
| `full-decode` | `generated-static` | 421.99 / 466.09 | 13,764 / 14,893 | 66.75 / 81.82 | 0.9245 |
| `full-resident` | `generated-host` | 438.01 / 502.17 | 14,175 / 16,041 | 79.53 / 92.43 | 0.8838 |
| `full-heap` | `generated-host` | 437.93 / 502.44 | 14,177 / 16,042 | 79.53 / 92.41 | 0.8839 |
| `full-interpret` | `generated-host` | 12.09 / 29.93 | 426 / 1,166 | 16.57 / 17.23 | 0.9619 |
| `full-peak` | `generated-host` | 12.11 / 29.52 | 430 / 1,170 | 31.70 / 32.34 | 0.9835 |
| `sparse-resident` | `generated-host` | 428.17 / 473.96 | 13,914 / 15,044 | 80.56 / 95.95 | 0.9251 |
| `sparse-heap` | `generated-host` | 427.69 / 474.50 | 13,916 / 15,046 | 80.55 / 95.99 | 0.9250 |
| `holdout-resident` | `generated-host` | 1,437 / 1,534 | 44,954 / 48,488 | 84.88 / 97.59 | 0.9413 |
| `holdout-sparse-resident` | `generated-host` | 1,415 / 1,450 | 44,304 / 45,851 | 85.59 / 101.24 | 0.9878 |
| `large-decode` | `slab` | 46,545 / 118,596 | 1,516,265 / 4,312,346 | 107.91 / 111.37 | 0.9821 |
| `large-resident` | `generated-host` | 122,110 / 127,100 | 4,383,710 / 4,666,985 | 97.44 / 122.05 | 0.9838 |
| `text-ascii-16-resident` | `generated-host` | 162.17 / 183.73 | 5,229 / 5,916 | 78.31 / 78.72 | 0.9954 |
| `text-ascii-256-resident` | `generated-host` | 169.48 / 189.43 | 5,404 / 6,062 | 79.39 / 79.78 | 0.9957 |
| `text-ascii-4096-resident` | `generated-host` | 290.28 / 315.91 | 7,373 / 8,044 | 85.51 / 86.56 | 0.9883 |
| `text-utf8-16-resident` | `generated-host` | 176.82 / 200.81 | 5,832 / 6,530 | 78.31 / 79.82 | 0.9814 |
| `text-utf8-256-resident` | `generated-host` | 327.15 / 348.22 | 11,294 / 11,940 | 89.96 / 90.31 | 0.9964 |
| `text-utf8-4096-resident` | `generated-host` | 403.47 / 2,802.63 | 10,092 / 97,193 | 85.59 / 137.30 | 0.6237 |
| `text-varied-4096-resident` | `generated-host` | 1,965 / 2,810 | 75,024 / 97,192 | 103.30 / 137.34 | 0.7720 |

The tightest time and instruction comparisons were on the sparse
holdout. The largest single-fork ratios were 0.9878 and 0.9664
respectively. The smallest RSS lead was **336 KiB** on 256-byte
Unicode. Sub-MiB differences warrant rechecking on other hosts.

The first build-time plan fork ran only 16.2% of measured instructions
on performance cores. It still took 1,414 ns against 8,278 ns for
runtime binding. The other 319 processes reported all measured
instructions on performance cores. After that first fork, cycles per
elapsed nanosecond ranged from 4.31 to 4.66. The final 114 processes
had a median of 4.61, compared with 0.74 in the earlier pass.

## What changed

On the [earlier run](../arm64-protobuf-20261229/), generated host reads won
six of eight wall-time pairs on `text-varied-4096-resident`. A JDK decoder
loop accounted for 583 of 752 samples in that reader. The field changes
scalar values throughout each row, with a repeating sequence of one-,
three- and four-byte widths. This exercises a different path from the
short repeated block in `text-utf8-4096-resident`.

The generated decoder can now write exactly two UTF-16 units at a time.
Each four-byte group may be two two-byte scalars, a three-byte scalar
beside ASCII in either order, or one supplementary scalar. The decoder
checks the lead and continuation bytes, rejects overlong encodings,
surrogates and out-of-range scalars, and creates an owned Java string.
It does not retain the wire input.

The existing budget check, short-field and repeated-block paths run
first. The new loop requires at least 512 bytes, a length divisible by
four, non-ASCII in the first eight bytes and the Truffle provider. A
change in layout can send the entire field back to the general decoder
after allocating temporary storage. The measured speedup applies to
the tested layout. Ordinary prose with irregular widths can behave
differently.

## Trials against the earlier image

Each screen ran eight forks on four inputs, comparing the candidate,
the prior generated host reader and protobuf-java. The `-before` image
hash matches the [previous confirmation](../arm64-protobuf-20261229/matched/manifest.json).
[Paired ratios and full ranges](ratios.tsv) retain both controls.

The [first trial](pairs/summary.json.gz) decoded into an exact-size
character array and called the Java string constructor. On varied
text, peak RSS fell from 136.84 to 100.83 MiB. Time rose from 2,760
to 3,044 ns and instructions from 96,738 to 110,299. We dropped it.
On a separate development Mac, 233 of 821 main-thread samples fell
in `StringUTF16.toBytes` and another 105 in the three-byte decoder
helper. That led to bulk string construction with TruffleString and
inlining the ASCII-first case.

The [adopted trial](chars/summary.json.gz) beat both the old image
and protobuf-java in **all eight varied-text pairs on all three
metrics**. The table shows process medians. The last column reports
the median of the eight per-fork ratios against the earlier image.

| Varied 4 KiB field | Previous reader | New reader | protobuf-java | New / previous |
|---|---:|---:|---:|---:|
| ns per message | 2,757.01 | 1,962.26 | 2,799.98 | 0.7121 |
| Instructions per message | 96,746 | 75,017 | 97,179 | 0.7754 |
| Peak RSS in MiB | 136.83 | 103.31 | 137.33 | 0.7550 |

The [allocation replay](chars/memory.json.gz) measured 8,718.5 Java
bytes per varied row, down from 16,878.5, against 17,014.5 for stock.
On repeated text the new and old readers both allocated 4,646.5 bytes
per row. With a 16 MiB young generation, varied-text RSS was 39.66 MiB
for the new reader and 39.56 MiB for the old one. The default-heap RSS
gain depends on GC settings.

The other three inputs bypass the new loop. Against the previous
image, paired median time changed by −0.52% for 4 KiB ASCII, +0.36%
for 256-byte UTF-8 and −0.09% for 4 KiB repeated UTF-8. Instructions
rose 0.10% and 0.23% on the latter two. All three increased peak RSS
by 0.06 to 0.17 MiB. The first ASCII fork took 438 ns on the new reader
and 440 ns on the old one against 321 ns for stock. The new reader
beat stock in the other seven time pairs. All observations are retained.

## The change in cycles per nanosecond in the first full pass

The [first 320 scores](closed/samples.jsonl.gz) show a sustained change
in the ratio of task cycles to elapsed nanoseconds. Its median was 4.56
for the first 199 processes and 3.65 for the next seven. For all 114
remaining processes it was between 0.728 and 0.743. The shift began
during large reads and persisted throughout the text cases. This
counter ratio can also reflect scheduling. It does not identify a
hardware clock rate or the cause of the slowdown.

The [first pass](closed/winners.tsv) won all 152 time and instruction
pairs. RSS won 135 of 152. The large resident reader lost the last
RSS pair, and 4 KiB ASCII and repeated UTF-8 lost all eight RSS pairs.
That gives 17 of 19 groups by medians and 16 of 19 by the strict test.
The [memory replay](closed/memory.json.gz) also shows the sensitivity
of peak RSS. During that replay, repeated text took 80.09 versus
79.44 MiB even though Java allocation was 4,646.5 versus 17,014.5
bytes per message.

We kept the entire pass and repeated all 19 groups together with a
temporary macOS `caffeinate -disu` assertion. Both passes used identical
image hashes, score drivers, work counts and checksums. No individual forks
were replaced or removed. The tables describe the runs separately.

The first diagnostic replay series reached 26 complete profiles. The
next workload, sized from the slow ASCII measurements, finished in
338 ms. The one-second sampler included a wait at the end. The profiler
rejected that sample and stopped. The raw files are preserved separately
under `profiles/closed/` in the archive.

The [profiler](../../../tools/bench/darwin_profile.py) now saves any
such short replay and retries once with a longer loop. A local test
with the affected input captured 755 main-thread samples with zero
unresolved leaves after retrying. Only the diagnostic harness changed
between the passes. Scored work and the score driver stayed identical.

## Measurement conditions

The [consumer workload](../../comparison/CONSUMER.md) uses 32
`google.protobuf.Type` messages per batch except for plan opening. The
ordinary, holdout, large and text inputs all use that schema. Every
reader checks its output against an independent checksum. The same
wire corpus and setup are used for both host readers.

All comparisons ran on a 96 GiB Apple M5 Ultra on macOS 27.3.1 with
GitHub Actions and BuildBuddy offline. A separate Mac built GraalVM
CE 25.7.0-elide.16 Native Images with the compatibility ISA, `-O2`,
serial GC, a 1 GiB runtime heap limit and no PGO. Time and task-wide
Darwin instructions cover the fixed work. Instructions include system
work and a small synchronization cost. Peak RSS covers the entire
process including setup, warmup and compilation. Cores were unpinned.

## Profiling

The [memory controls](steady/memory.json.gz) compare default and
16 MiB young generations. At default settings, the generated host
reader allocated 1,072 Java bytes per full heap row, compared with
1,559.5 for stock. On the varied field those values were 8,718.5 and
17,014.5. The [profile replays](steady/profiles.json.gz) use a separate
symbol-bearing image. The diagnostic runs never enter the scores.

[All 40 combinations](profile-coverage.tsv) have JFR execution samples,
native memory peak events, process logs and one-second stack samples
from the confirmation. Across 33,853 main-thread samples, six leaves
were unresolved and 187 mapped to compiled Truffle roots. Inlined
guest methods and source lines can be missing.

On the varied field, 676 of 844 generated-reader samples landed in
`GeneratedInput.pairedText`. Another 39 were in the UTF-16 attribute
intrinsic and 30 in TruffleString's character-array conversion. The
stock reader spent 659 of 848 samples in the JDK UTF-8 to UTF-16 loop.
On repeated text the generated reader spent 135 of 849 samples in
`String.repeat`.

## Checks and reproduction

All seven Bazel targets passed, including allocation, compiled-graph,
JIT matrix, protobuf runtime, correctness, consumer smoke and benchmark
driver tests. The Native Image smoke exercised 189 cells. Regression
tests cover exact and insufficient budgets, literal U+FFFD, input
mutation, late layout changes and invalid scalars inside valid prefixes.

A separate strict JDK comparison covered 565,632 slices, with 136,037
valid and 429,595 malformed. It passed on HotSpot both with and without
the Truffle provider, and in a Native Image with the provider. An
isolated HotSpot probe of just the varied field on the development Mac
recorded 2,188, 2,025 and 1,847 ns with the provider and 4,295, 4,073 and
4,110 ns without it in the last three iterations. These single-process
observations are separate from the Native Image scores.

The local archive `build/goal/protobuf-close.zip` includes the 40 raw
confirmation profiles, the development profile of the dropped trial,
diagnostic logs, test transcripts and probe sources. From the repository
root or the unpacked archive, run the [verifier](../arm64-protobuf-20261229/verify.py).

```sh
python3 benchmarks/results/arm64-protobuf-20261229/verify.py benchmarks/results/arm64-protobuf-close-20261229
```

The verifier checks the per-process commands, counts, checksums and
pairing order. It rebuilds the summaries, winners and scoreboards,
checks the driver and trial patch digests, and verifies the raw JFR,
log and sample hashes when the archive is unpacked. Trial patches apply
to the revision preceding the plus sign in each manifest.

To reproduce the confirmation, follow the [Apple silicon setup](../../../docs/BENCHMARKS.md#apple-silicon-companion)
and unpack the [selection driver](steady/darwin_work.py.gz) over the
staged `tools/bench/darwin_work.py`. It selects one reader per group
before measurement and keeps all controls. Use a fresh output directory.

```sh
caffeinate -disu python3 tools/bench/darwin_work.py --images images \
  --revision "$(cat REVISION)" --suite protobuf --forks 8 --output runs/steady
```

Use the reader and rival names in the [manifest](steady/manifest.json)
for the profile replay. The exact score, memory and profile commands
are in `validation/steady/capture` in the archive.
