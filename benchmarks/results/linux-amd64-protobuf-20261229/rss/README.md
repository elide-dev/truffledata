# Linux amd64 protobuf RSS consistency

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
snapshots. The executable needs the same heap on either filesystem.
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
