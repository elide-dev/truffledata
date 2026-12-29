# Rejected experiment with singleton arrays

The [trial](source.patch.gz) stored one validated normalized element in
`DataArray` directly. It retained checks on ownership transfer, array
storage and index bounds. This removed two backing arrays from each
short ASCII row and saved 32 Java bytes per row. The targeted workload's
peak RSS rose by 80 KiB and time rose 0.44% despite executing 1.19%
fewer instructions. RSS rose in ten of twelve groups. We left the
production representation unchanged.

[The driver](../pair-single.py) staged the trial and rebased baseline
in fresh private tmpfs directories on the measurement host. It alternated
the same readers at full work counts, checked the hashes before and after,
then replayed allocations. The tables give medians of eight paired ratios
for time and instructions, median paired differences in peak KiB and
median Java bytes per row from three allocation observations.

| Group | Time | Instructions | Δ RSS, KiB | Before B/row | Trial B/row |
|---|---:|---:|---:|---:|---:|
| `full-decode` | -0.47% | -0.04% | -96 | 1,004 | 996 |
| `full-resident` | -0.51% | -0.02% | +444 | 1,005 | 997 |
| `full-heap` | -0.80% | -0.02% | +450 | 1,005 | 997 |
| `full-peak` | +0.42% | +1.24% | +90 | 1 | 1 |
| `sparse-resident` | -0.95% | -0.13% | +834 | 1,005 | 997 |
| `sparse-heap` | -1.09% | -0.14% | +790 | 1,005 | 997 |
| `holdout-sparse-resident` | +1.04% | -0.03% | +416 | 3,821.5 | 3,813.5 |
| `large-resident` | -1.48% | +0.17% | +1,154 | 280,269.5 | 280,261.5 |
| `text-ascii-16-resident` | +0.44% | -1.19% | +80 | 398.5 | 366.5 |
| `text-ascii-256-resident` | +3.29% | -0.93% | -324 | 638.5 | 606.5 |
| `text-utf8-16-resident` | +0.41% | -1.01% | +454 | 462.5 | 430.5 |
| `text-varied-4096-resident` | -0.34% | -0.06% | +668 | 8,622.5 | 8,590.5 |

The [192 scores](samples.jsonl.gz), [allocation records](allocations.json.gz)
and [trial image digest](score.sha256) are separate from the rebased
comparison against stock. The initial driver stopped on a list/tuple
type mismatch before recording any observations. The corrected driver
completed without retrying scores.
