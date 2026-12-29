# Short repeated fields in generated protobuf messages

The [paired trial](scoreboard.tsv) used two Native Images, each on
tmpfs. The same public reader ran the same fixed work in alternating
order for eight pairs per group. The [production diff](source.patch.gz)
and [manifest](manifest.json) identify the trial by hash.
The score image was identical to the `306248ff` confirmations.

Complete messages with one or two repeated entries can construct the
final owned array directly. A third entry spills to a mutable list.
Decoders that merge partial messages, defer child completion or track
retained budgets keep the existing path. Every element still charges
the input's cell budget before storage. The new tests mix packed and
unpacked fields, nested repeated messages and strings, overwrite input
after decode and check limits at the spill boundary.

The time and instruction columns show the median percentage change
across paired ratios. RSS is the median of paired changes in peak KiB.
The last columns show the median of three separate Java allocation
observations in bytes per row. These counters omit native allocations
and differ from the whole-process high-water mark.

| Group | Time | Instructions | Δ RSS, KiB | Before B/row | After B/row |
|---|---:|---:|---:|---:|---:|
| `full-decode` | -3.86% | -1.82% | -118 | 1,071 | 1,004 |
| `full-resident` | -2.98% | -1.73% | -58 | 1,072 | 1,005 |
| `full-heap` | -4.22% | -1.73% | -58 | 1,072 | 1,005 |
| `full-peak` | -3.97% | +0.00% | +52 | 1 | 1 |
| `sparse-resident` | -4.08% | -1.77% | -106 | 1,072 | 1,005 |
| `sparse-heap` | -4.08% | -1.77% | -94 | 1,072 | 1,005 |
| `holdout-sparse-resident` | +1.27% | -0.49% | -1,326 | 3,933 | 3,821.5 |
| `large-resident` | +0.62% | +0.61% | -2,092 | 278,313.5 | 280,269.5 |
| `text-ascii-16-resident` | -4.16% | -6.89% | +318 | 494.5 | 398.5 |
| `text-ascii-256-resident` | -2.75% | -5.24% | -906 | 734.5 | 638.5 |
| `text-utf8-256-resident` | -4.08% | -4.91% | -430 | 806.5 | 710.5 |
| `text-varied-4096-resident` | -0.90% | -0.33% | -954 | 8,718.5 | 8,622.5 |

Peak RSS declined in ten groups. Full and sparse reads saved 67 Java
bytes per row and 58–106 KiB of peak RSS. Large reads gave the biggest
RSS reduction while spending 1,956 extra Java bytes per row and slightly
more time and instructions. Sparse holdout reads took 1.27% longer.
The shortest ASCII case spent 318 KiB more RSS despite allocating 96
fewer bytes per row. The retained full-peak loop allocated the same
amount and its RSS rose by 52 KiB. The trial compares whole builds,
so code layout, mapped pages and GC also affect these results.

All seven Bazel targets passed, including allocation, compiled graph,
JIT matrix, runtime, correctness, consumer smoke and benchmark tooling.
The score binary passed all 189 native smoke cases. The initial tight
budget test loaded unrelated definitions and exceeded its own fixture
limit. The corrected test loads only its recursive type.

[The trial driver](../repeats.py) ran in the staged `compact` directory,
beside `ram1`, using the same `tools/bench` scripts as the
[confirmation](../rss/). Its [192 scores](samples.jsonl.gz) and
[24 allocation replays](allocations.json.gz) are separate from the
full comparisons against stock.
