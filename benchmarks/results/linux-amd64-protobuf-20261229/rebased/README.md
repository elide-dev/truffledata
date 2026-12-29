# Linux amd64 protobuf after the main rebase

## Rebuilt baseline at `4855fd5a`

All [19 groups](../rebase/winners.tsv) won all eight comparisons on
each metric. The narrowest RSS lead was 140 KiB on 16-byte ASCII. The
[previous transfer](../rss/#the-remaining-miss) missed one pair by
308 KiB in that group. The median lead actually decreased, from 768 to
722 KiB. These captures use different builds with different executable
mappings. The sweep alone cannot establish a memory improvement.

| 16-byte ASCII, eight forks | Generated host reader | protobuf-java |
|---|---:|---:|
| Median time per row | 201.26 ns | 245.26 ns |
| Median user instructions per row | 4,293 | 5,156 |
| Median process peak RSS | 95.21 MiB | 95.88 MiB |

The [scoreboard](../rebase/scoreboard.tsv) gives ratios paired within
each fork. The table shows medians of the separate process readings.
The 320 scored processes followed the [Linux protocol](../README.md#reproducing-the-measurements)
on CPU 12 of the same Threadripper PRO 9965WX, immediately after
transferring a new disk file with `rsync`. All reader choices, controls,
checksums, work counts, heap settings and measurement boundaries stayed
fixed. Each selected reader had to beat every control on all three
metrics within a fork. For plan opening the control is the runtime plan.

## Evidence

The [commit map](commits.tsv) connects the 36 local commits recorded
before the rebase to their equivalents on `10b77eec`. Each commit's
diff against its parent was checked for equality. The original manifests
retain the source hashes used to build their images. Both the score and
diagnostic binaries changed after rebuilding on main.

[Per-fork records](../rebase/samples.jsonl.gz), [RSS margins](margins.tsv),
[profile coverage](../profile-coverage.tsv), [production RSS replays](../rebase/rss.json.gz)
and [allocation observations](../rebase/allocations.json.gz) are included.
Run [the verifier](../verify.py) from the checkout or the unpacked archive.

The 40 diagnostic profiles have 22,344 perf samples with no unresolved
leaves and 3,141 JFR execution samples. All 38 per-row allocation probes
completed. The SMT sibling averaged 99.99% idle over 39 samples. No
scores or profiles were retried.
