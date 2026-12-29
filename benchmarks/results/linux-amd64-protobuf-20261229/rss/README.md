# Linux amd64 protobuf RSS consistency

**All 19 groups won on paired medians in all four captures at
`306248ff`.** Across two disk files and two tmpfs copies, the selected
readers won 608/608 wall-time and instruction comparisons and 607/608
peak RSS comparisons. The single miss occurred on a fresh disk transfer.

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
| [Disk, fresh transfer](../transfer/scoreboard.tsv) | 152/152 | 152/152 | 151/152 | 776 KiB | −308 KiB |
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

### The remaining miss

For the [fresh transfer](../transfer/samples.jsonl.gz), the score binary
was sent with `rsync` immediately before preflight and smoke, matching
the original disk workflow. RSS wins rose from 146 to 151 and the
typical range fell from 980 to 776 KiB. All five groups with previous
misses cleared all eight pairs. In `text-ascii-16-resident` the last
pair combined TruffleData's highest peak (103,248 KiB) with stock's
lowest (102,940 KiB). The median lead in that group was 768 KiB.
The other three captures won every fork in that group.

The separate short-ASCII production replay measured 51,204 KiB of
anonymous RSS for the reader and 51,248 for stock at loop exit. The
corresponding file RSS values were 50,932 and 51,924 KiB. This leaves
little anonymous memory advantage. The snapshot comes from a different
process, so it cannot establish the exact cause of that fork's loss.

### File placement and peak RSS

The local disk copy was made about six minutes before launch. It and
the fresh transfer were byte-identical. Their full-resident production
replays differed by 4 KiB of anonymous RSS and 13,012 KiB of file RSS.
The paired decoder trial saved 58 KiB of peak RSS in that workload.
The table separates the scored whole-process peak from the independent
loop-exit measurements. All values are KiB.

| Full-resident generated reader | Scored median peak | Loop exit | Anonymous | File | Shared |
|---|---:|---:|---:|---:|---:|
| Previous transfer | 103,824 | 100,944 | 49,716 | 51,228 | 0 |
| Local copy | 90,944 | 88,204 | 49,804 | 38,400 | 0 |
| Fresh transfer | 103,296 | 101,220 | 49,808 | 51,412 | 0 |
| tmpfs 1 | 90,616 | 88,136 | 49,804 | 2,680 | 35,652 |
| tmpfs 2 | 90,606 | 88,128 | 49,808 | 2,680 | 35,640 |

### Capture details

[The runner](../../../../tools/bench/protobuf_rss.py) staged two pairs
of files. Both score runs finished before profiling began. The
[first](../compact1/staging.json) and [second](../compact2/staging.json) staging receipts
record the independent paths and matching production and diagnostic
hashes. [Java allocations](alloc-replay.py) were replayed on a third
byte-identical score file after the temporary files were removed.
The [local disk copy](../disk/manifest.json) and [fresh transfer](../transfer/manifest.json)
followed on the same CPU using the original fixed-work and profiling
commands. Their score and diagnostic image hashes match both tmpfs runs.

The [combined CPU trace](compact-coupling.txt.gz) covers both tmpfs
runs and their profiles. CPU 36 averaged 99.98% idle over 167 samples.
The 80 profiles contain 56,300 perf samples with zero unresolved leaves
and 7,618 JFR execution samples. The profiler extended the stock sparse
holdout recording on both copies and the generated varied-text recording
on the first copy to capture compiled guest frames. The original short
recordings are in the raw archive. No scores were retried.

CPU 36 was idle in all 39 local-copy and 38 fresh-transfer samples.
Across all four `306248ff` runs the [160 profiles](../profile-coverage.tsv)
contain 101,323 perf samples, zero unresolved leaves, 13,912 JFR
execution samples and native memory peak events for every reader.
There were 152 separate allocation replays. Plan opening has no
per-row allocation probe.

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
