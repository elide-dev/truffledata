# HTTP parser comparison

Run `benchmarks/http/run.sh "$BEMO_REPO"` with `JAVA_HOME` pointing
to GraalVM 25 and a local clone of [Bemo](https://github.com/elide-dev/bemo).
Use a full clone including v0.8.0 and fetch the DATA probe if needed.

```sh
git -C "$BEMO_REPO" fetch origin refs/pull/124/head
benchmarks/http/run.sh "$BEMO_REPO"
```

[Extraction](extract.py) reads pinned Git blobs and writes ignored Rust
files in the harness. It uses the v0.8.0 request parser and the parser
from before PR 10, with three CRLF checks matching the measured reference.
To substitute a trusted compatible `parse_head` source, pass
`--reference "$REPO" "$REV" "$PATH_IN_REPO"` after the Bemo path. The
[parser and interop tests](../../http/) run independently.

| Variant | Work |
| --- | --- |
| incremental | Bemo head parser, completed lines retained, ntex-httparse 2.4.2 |
| reparse | Request parser that restarts at each prefix, ntex-httparse 2.5.0 |
| inc25, re24 | Same two algorithms with parser dependencies exchanged |
| httparse | 1.10.1 with uninitialized header slots, converted to spans |
| batch | TruffleData's request or response parser with resumable 2.5.0 header blocks |
| peek | Bemo PR 124 DATA-header probe |
| h2 | h2 0.4.21 frame head plus length and matching DATA checks |
| frame | TruffleData frame prefix projected to the same packed DATA result |

Before timing, the Rust driver checks start lines, status or method,
spans, header order, consumed length and connection preference across
implementations on valid inputs. All request paths classify the method.
Each parser sees the same growing slices. There are 24 rounds with
rotating and reversed order, with iterations calibrated separately per
case. Rust measures a mixed frame loop as well. Native Image uses a
single unpadded DATA prefix for the header check. Compare the
[recorded results](../results/http-heads-20261228/) with
`python3 benchmarks/http/compare.py benchmarks/results/http-heads-20261228/*.csv`.
