# Rejected experiment with short ASCII fields

The [trial](source.patch.gz) tested the first and last eight bytes of
8–16 byte fields for ASCII before attempting a bulk copy. Non-ASCII
fields kept the UTF-8 decoder. The trial passed the generated field,
malformed input and ownership tests.

Full and sparse reads took 3.33–3.82% less time. Peak RSS increased
in eleven of twelve groups. In the targeted 16-byte ASCII workload
the trial took 1.95% longer and used 482 KiB more peak RSS despite
executing 1.79% fewer instructions. We retained the existing decoder.

The [driver](pair-short.py.gz) uses the same protocol as the
[singleton experiment](../single-pair/). The table reports medians
of eight paired ratios for time and instructions, median paired
differences in peak KiB and median Java bytes per row from three
allocation observations. The [192 scores](samples.jsonl.gz) and
[allocation records](allocations.json.gz) compare the generated
reader with the same reader in the rebased baseline.

| Group | Time | Instructions | Δ RSS, KiB | Before B/row | Trial B/row |
|---|---:|---:|---:|---:|---:|
| `full-decode` | -3.72% | -2.41% | +768 | 1,004 | 1,004 |
| `full-resident` | -3.46% | -2.33% | +378 | 1,005 | 1,005 |
| `full-heap` | -3.39% | -2.33% | +450 | 1,005 | 1,005 |
| `full-peak` | +1.33% | -0.00% | +38 | 1 | 1 |
| `sparse-resident` | -3.82% | -2.38% | +474 | 1,005 | 1,005 |
| `sparse-heap` | -3.33% | -2.38% | +380 | 1,005 | 1,005 |
| `holdout-sparse-resident` | +2.96% | +0.83% | -90 | 3,821.5 | 3,821.5 |
| `large-resident` | -4.22% | -2.29% | +2,968 | 280,269.5 | 280,269.5 |
| `text-ascii-16-resident` | +1.95% | -1.79% | +482 | 398.5 | 398.5 |
| `text-ascii-256-resident` | +1.41% | -0.24% | +432 | 638.5 | 638.5 |
| `text-utf8-16-resident` | +4.70% | +0.02% | +386 | 462.5 | 462.5 |
| `text-varied-4096-resident` | -0.09% | -0.02% | +486 | 8,622.5 | 8,622.5 |
