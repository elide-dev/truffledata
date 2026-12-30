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
| buffered | Isolated replays only. The same parser lends its field index until the next call |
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

## Isolate a parser in Native Image

Use `--prepare` to build the probes, write the corpus and run the Rust
cross-checks without timing. On a host with the five Rust files from
`extract.py` already staged in `src/`, substitute `--extracted` for the
path to Bemo.

```sh
benchmarks/http/run.sh --prepare "$BEMO_REPO"
cd benchmarks/http
./static-only get-60 batch 1000000
./static-only get-60 buffered 1000000
./static-only get-60 httparse 1000000
./static-only data-9 frame 1000000
```

Each invocation takes a case, variant and positive replay count, warms
up for one tenth of the count (at least one replay) and prints one JSON
object. The elapsed nanoseconds cover only the requested replays. Use
equal counts across variants within a case. Peak process RSS includes
startup, input loading and warmup. HTTP/1 head variants return zero
after consuming the result in Rust, so the preparation checks establish
parity. For `data-9`, the probe checks the sum of the packed DATA headers.
Both TruffleData variants produce an ordered index. `batch` owns that
index. `buffered` consumes it before parser reuse and excludes detachment.
The httparse control builds its original vector of 32-bit spans. Each
reader starts with a fresh parser for each replay. The 24-round legacy
comparison keeps its original variants.

The static probe measures one native call per replay, including all
prefixes. It excludes transport I/O and the Java snapshot API.

## Compare inline header capacities

After extracting the Bemo sources, stage three copies of the HTTP benchmark.
The four-slot image uses the production source unchanged. The other copies
change only the inline field count of `Parser` and `Head` together. The source
digests in `sources.json` include the extracted comparables. All three copies
use 16-bit offsets. To test against the previous two-slot parser with 32-bit
offsets, build that image from `fd133ce8`.

```sh
out=$(mktemp -d)
python3 benchmarks/http/stage_capacity.py "$out"
for slots in 2 4 8; do
  (cd "$out/$slots/benchmarks/http" && ./run.sh --prepare --extracted && ./profile.sh) || exit 1
done
```

Use the same toolchain and build flags for each capacity. Each `--prepare`
checks the corpus before scoring. Run the three `static-only` probes with
identical inputs and counts in rotating, reversed pairs. Compare `batch`
from the four-slot image with the two-slot control on all 18 HTTP/1 cases,
including fragmented heads and the short GET. Include `httparse` from each matching image on
`response-106`. This comparison includes each parser's header storage and
destruction costs. Use `target/profile/http-fixed-profile` only for diagnostic
replays. DATA headers do not use this storage.
