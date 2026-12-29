# Linux amd64 protobuf RSS consistency

## Short repeated fields at `306248ff`

The [decoder change](../compact-pair/) delays list allocation until a
third repeated value arrives in a complete message. Peak RSS fell in
10 of 12 paired workloads, with a 2,092 KiB median drop for large
reads. The sparse holdout and large reads took 1.27% and 0.62% longer,
respectively. Short ASCII reads allocated 96 fewer Java bytes per row
while their peak RSS rose by 318 KiB.

The [new measurements](compact.tsv) use the same 19 groups and all the
same controls. Plan opening compares static and runtime binding. The
other groups compare against protobuf-java. Each row below covers 320
fresh processes and 152 paired comparisons on each metric.

| Image location | Time wins | Instruction wins | RSS wins | Median RSS range | Smallest lead |
|---|---:|---:|---:|---:|---:|
| [Disk, local copy](../disk/scoreboard.tsv) | 152/152 | 152/152 | 152/152 | 328 KiB | 488 KiB |
| [tmpfs 1](../compact1/scoreboard.tsv) | 152/152 | 152/152 | 152/152 | 96 KiB | 536 KiB |
| [tmpfs 2](../compact2/scoreboard.tsv) | 152/152 | 152/152 | 152/152 | 100 KiB | 492 KiB |

Across the two tmpfs copies, the worst lead improved from 156 to
492 KiB and the closest case moved from full-resident to 16-byte
ASCII. Within each copy the typical eight-fork range widened slightly.
Between copies, the median absolute shift in a reader's median RSS
stayed at 12 KiB across the 19 groups. The largest such shift fell
from 608 KiB on varied 4 KiB text to 248 KiB on large decode.
These are observations on one host. File placement, GC and code layout
can all change an individual margin.

The local disk copy was made about six minutes before launch. Relative
to the original disk capture, full-resident loop-exit file RSS dropped
from 51,228 to 38,400 KiB and anonymous RSS rose from 49,716 to 49,804
KiB. The 12.5 MiB file difference dwarfs the 58 KiB median peak saving
in the paired trial. Assigning that drop to the decoder would vastly
overstate the production benefit.

### Capture details

[The runner](../../../../tools/bench/protobuf_rss.py) staged two pairs
of files. Both score runs finished before profiling began. The
[staging receipts](../compact1/staging.json) and [second receipt](../compact2/staging.json)
record the independent paths and matching production and diagnostic
hashes. [Java allocations](alloc-replay.py) were replayed on a third
byte-identical score file after the temporary files were removed.
The ordinary [disk comparison](../disk/manifest.json) followed on
the same CPU using the original fixed-work and profiling commands.

The [combined CPU trace](compact-coupling.txt.gz) covers both tmpfs
runs and their profiles. CPU 36 averaged 99.98% idle over 167 samples.
The 80 profiles contain 56,300 perf samples with zero unresolved leaves
and 7,618 JFR execution samples. The profiler extended the stock sparse
holdout recording on both copies and the generated varied-text recording
on the first copy to capture compiled guest frames. The original short
recordings are in the raw archive. No scores were retried.

## Same executable, different mappings

Two independent tmpfs copies of the original `83f349a6` image won
**304 of 304 paired comparisons on each metric**. The original disk run
missed six RSS comparisons. All three used the [same 19 groups](../README.md),
eight rotated forks, readers, controls, counts, checksums and `-Xmx1g`.
Each fork had to beat every control, including stock interop where present.
All results include startup, warmup, the fixed loop and shutdown in GNU time's
whole-process peak RSS. No scores were discarded or adjusted.

| Image location | Time wins | Instruction wins | RSS wins | Median RSS range | Smallest lead |
|---|---:|---:|---:|---:|---:|
| [Disk](../text/scoreboard.tsv) | 152/152 | 152/152 | 146/152 | 980 KiB | −600 KiB |
| [tmpfs 1](../ram1/scoreboard.tsv) | 152/152 | 152/152 | 152/152 | 76 KiB | 156 KiB |
| [tmpfs 2](../ram2/scoreboard.tsv) | 152/152 | 152/152 | 152/152 | 64 KiB | 204 KiB |

The [per-group ranges and leads](margins.tsv) use the reader's maximum
minus minimum peak over eight forks and the lowest control peak minus
the reader's peak within each fork. The table reports the median of 19
ranges and the minimum of all 152 leads.

| Groups with misses on disk | Worst lead on disk, KiB | tmpfs 1 | tmpfs 2 |
|---|---:|---:|---:|
| full-resident | −36 | 156 | 204 |
| full-heap | −600 | 232 | 232 |
| full-peak | −516 | 348 | 680 |
| sparse-heap | −424 | 868 | 1,284 |
| text-ascii-256-resident | −220 | 612 | 512 |

This isolates a measurement condition. The full-resident generated reader's
loop-exit anonymous RSS was 49,716 / 49,712 / 49,716 KiB in the production
image replays. File RSS was 51,228 / 2,712 / 2,656 KiB and shared-memory
RSS was 0 / 35,784 / 35,772 KiB. All three components count toward RSS.
The shift in mapped pages explains nearly the entire change in these
snapshots. Both runs used the same heap limit.
Staging also consumes about 149 MiB of host memory per pair of production
and diagnostic image files, outside the individual process peaks.

### Diagnostic controls

* [192 process replays](probe.jsonl.gz) captured `/proc` status and
  `smaps` at warmup and loop exit on the [original and two private disk
  copies](probe.py). One private copy received a single
  `POSIX_FADV_DONTNEED` hint before its final hash check. No global
  cache settings changed. In that copy's eight full-peak generated
  reads, anonymous RSS spanned 8 KiB and the executable code mapping
  spanned 3,392 KiB. Full-resident anonymous medians across the three
  files were 50,780 / 50,782 / 50,782 KiB, while file medians were
  39,302 / 51,504 / 39,308 KiB.
* [224 further processes](screen.jsonl.gz) tested [four conditions](screen.py)
  on seven groups against stock. Both `-Xmn16m` and
  `-XX:InitialCollectionPolicy=Proportionate` reduced absolute full-decode
  peak RSS but lost that comparison in all four forks. A 16 MiB young
  generation raised large-resident peak RSS from 103.0 to 176.3 MiB and
  loop time from 148.6 to 247.3 µs per row. Each option applied equally
  to both readers. Neither option was adopted.

These diagnostics used the selected reader and stock only. The complete
scored comparisons retained every rival.

### Profiling and reproduction

[The initial capture script](capture.sh) staged `text` as `ram1` and
`ram2` and checked SHA-256 before and after scoring. Both copies then
ran the [production RSS and diagnostic replays](../README.md#reproducing-the-measurements)
and [allocation probes](../allocation.py) serially on CPU 12.
CPU 36 averaged 99.99% and 100% idle over 39 samples each.
The [80 profiles](../profile-coverage.tsv) yielded 44,362 perf samples
with zero unresolved leaves and 6,210 JFR execution samples.
[The repeatable runner](../../../../docs/BENCHMARKS.md#repeating-the-linux-protobuf-rss-comparison)
automates staging, smoke, scoring and profiling, then removes its private
copies. Keep the ordinary disk comparison alongside this experiment.

Run [verify.py](../verify.py) from the checkout or unpacked profile archive
to recompute results and validate the score, profile and probe records.
