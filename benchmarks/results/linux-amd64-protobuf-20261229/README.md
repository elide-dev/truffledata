# Linux amd64 protobuf, December 29, 2026

**19 of 19 groups won on paired medians.** The same reader beat
every control on wall time, retired instructions and peak RSS in
each group. [16 groups won in all eight forks](tag/winners.tsv).
The [baseline](base/winners.tsv) won 18 groups on medians and 14
across every fork.

| Capture | Wall time | Instructions | Peak RSS | All metrics, all forks |
|---|---:|---:|---:|---:|
| [Baseline](base/scoreboard.tsv) at `606fdcf2` | 152/152 | 144/152 | 148/152 | 14/19 |
| [Tag and length reads](tag/scoreboard.tsv) at `a8bf932b` | 151/152 | 152/152 | 148/152 | 16/19 |

The [manifest](tag/manifest.json) uses exactly the reader choices,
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
win the strict comparison. [Raw process records](tag/samples.jsonl.gz)
preserve each observation. The scoreboard uses medians of paired ratios.

| Group | Reader | ns | Instructions | Peak MiB | Worst ratio |
|---|---|---:|---:|---:|---:|
| `full-plan-open` | `generated-static` | 900.02 / 9,717.81 | 16,548 / 187,330 | 39.91 / 94.72 | 0.4240 |
| `full-decode` | `generated-static` | 472.26 / 626.46 | 12,304 / 13,074 | 77.11 / 78.29 | 0.9894 |
| `full-resident` | `generated-host` | 484.86 / 663.59 | 12,731 / 14,050 | 100.77 / 101.12 | 1.0079 |
| `full-heap` | `generated-host` | 488.17 / 664.23 | 12,732 / 14,051 | 99.97 / 100.86 | 0.9971 |
| `full-interpret` | `generated-host` | 14.48 / 36.17 | 430 / 980 | 27.82 / 29.26 | 0.9579 |
| `full-peak` | `generated-host` | 14.33 / 36.36 | 431 / 981 | 51.42 / 52.90 | 0.9984 |
| `sparse-resident` | `generated-host` | 476.10 / 635.01 | 12,458 / 13,213 | 100.20 / 100.93 | 0.9972 |
| `sparse-heap` | `generated-host` | 478.50 / 632.84 | 12,459 / 13,215 | 100.19 / 100.92 | 0.9985 |
| `holdout-resident` | `generated-host` | 1,613 / 2,033 | 43,134 / 45,732 | 100.85 / 103.41 | 0.9852 |
| `holdout-sparse-resident` | `generated-host` | 1,595 / 1,944 | 42,454 / 43,495 | 100.43 / 105.90 | 0.9762 |
| `large-decode` | `slab` | 75,102 / 181,553 | 1,669,221 / 4,082,547 | 86.07 / 102.55 | 0.8441 |
| `large-resident` | `generated-host` | 153,340 / 201,808 | 4,109,569 / 4,448,905 | 113.80 / 120.94 | 0.9586 |
| `text-ascii-16-resident` | `generated-host` | 207.64 / 255.07 | 4,620 / 5,156 | 98.70 / 99.82 | 0.9941 |
| `text-ascii-256-resident` | `generated-host` | 314.58 / 343.00 | 6,167 / 6,679 | 100.10 / 101.17 | 0.9930 |
| `text-ascii-4096-resident` | `generated-host` | 1,342 / 1,399 | 30,227 / 30,729 | 105.75 / 107.71 | 1.0002 |
| `text-utf8-16-resident` | `generated-host` | 225.60 / 272.52 | 5,314 / 5,858 | 98.83 / 101.14 | 0.9821 |
| `text-utf8-256-resident` | `generated-host` | 533.58 / 573.61 | 13,965 / 14,470 | 108.80 / 109.51 | 1.0393 |
| `text-utf8-4096-resident` | `generated-host` | 590.65 / 4,907.22 | 9,395 / 147,819 | 105.93 / 122.33 | 0.8702 |
| `text-varied-4096-resident` | `generated-host` | 3,078 / 4,902 | 105,074 / 147,819 | 109.13 / 122.21 | 0.8973 |

The four higher RSS readings were in `full-resident` and
`text-utf8-256-resident`, two each. The largest was 3.93% above
stock. One 4 KiB ASCII timing exceeded stock by 0.018%.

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
allocation probes reported identical Java bytes per row across images.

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

Perf requests user call chains and reports kernel samples separately.
The profiles include injected Truffle symbols. Each compiled workload
requires a sampled guest frame. The baseline ASCII 4 KiB generated
reader needed a longer recording to see the guest. Its first recording
is preserved under `missing-guest/`. The longer run saw 49 guest frames.
No scores were retried. The local archive includes perf data, injected
data, stack reports, JFR recordings, native memory reports and
disassembly. The compressed JSON files here retain the measurements,
hot leaves and raw file hashes.

## Reproducing the measurements

All runs used the same AMD Ryzen Threadripper PRO 9965WX, Linux
7.0.0-56-generic and perf 7.0.14. Linux builds ran on BuildBuddy.
The measuring machine ran one process at a time pinned to logical CPU
12 with the performance governor. CPU 36 is its SMT sibling. The
`idle.txt.gz` and `coupling.txt.gz` files contain the preflight and
in-run mpstat records. This was a shared host without an exclusive
CPU reservation.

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
binary bytes.
