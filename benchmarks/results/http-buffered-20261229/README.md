# HTTP response heads on Native Image

The [reader comparison](REVISION) ran at `0079f29f` with 12 paired forks per
case on each host. The [retained-head experiment](retained/REVISION)
ran separately at `22abf7cc` after adding opt-in field packing.
Neither experiment changes JSON or protobuf. The HTTP parser uses Rust
and has no Myna dependency.

## One head per replay

All readers see the same 65-field, 1,821-byte response and the same
sequence of growing prefixes. The comparison excludes transport I/O,
body processing and the Java snapshot API. The original `batch` reader
owns its index. `buffered` lends the index until the next parse, as in
the production C adapter. Both resume parsing and create a fresh parser
for each replay. The original httparse driver restarts on each prefix
and builds an owned vector of 32-bit ranges.

The cards consistently show `buffered` against the original httparse
driver. Speedup is the reciprocal of the median paired time ratio.
Negative percentages mean lower cost. Each score uses one reader for
all three metrics. A tie on any metric precludes a win.

| Platform | Input | Speedup | Instructions | Peak RSS |
| --- | --- | ---: | ---: | ---: |
| Linux amd64 | Intact | 1.22× | −12.39% | −1.67% |
| Linux amd64 | 32 bytes | 14.17× | −92.30% | −0.06% |
| Linux amd64 | 8 bytes | 28.58× | −96.24% | −0.91% |
| macOS arm64 | Intact | 2.54× | −10.67% | −2.05% |
| macOS arm64 | 32 bytes | 37.34× | −93.07% | −1.73% |
| macOS arm64 | 8 bytes | 70.74× | −96.51% | −1.08% |

**Linux scored 3/3 on paired medians. The RSS lead did not repeat.**
All three [time and instruction ranges](linux-amd64/http/scoreboard.tsv)
favored the buffered reader. Every RSS range crossed parity. The
[24-pair tmpfs check](linux-amd64/tmpfs/scoreboard.tsv) used byte-identical
binaries and inputs. Its paired median peak RSS tied on intact and 32-byte
input and was 0.03% higher on 8-byte input. Time and instruction leads
held in every pair.

The [Linux mapping probe](linux-amd64/mapping.json.gz) paused separate
processes at the existing counter gates after warmup and after 1,000
replays. Across 12 pairs per case the median difference in anonymous
RSS was zero on all three inputs. The corresponding post-loop total RSS
differences were 0, +4 and 0 KiB. These are live snapshots. Process peaks
come from the scored runs and include startup, warmup and teardown.
A few pages of variation can change a strict win count.

The [alternative control](linux-amd64/inline-control/control.patch)
gives httparse an in-place array of 100 pairs of 16-bit ranges, checks
the same outputs and leaves the original driver unchanged in the main
capture. Against this control the buffered parser was 1.07×, 14.24× and
28.67× faster respectively. It executed fewer instructions in every
pair. Peak RSS tied twice and was 0.14% higher for 8-byte input.
See the [12-pair scores](linux-amd64/inline-control/scoreboard.tsv).
These results stay separate from the cards.

On [macOS arm64](macos-arm64/http/scoreboard.tsv) the buffered reader beat
httparse on all three metrics in every pair. Speedups were 2.54× intact,
37.34× at 32 bytes and 70.74× at 8 bytes.

## Paired change from the previous reader

The [paired driver](pair.py) verifies the earlier score binaries against
[their archived hashes](../close-248-20261229/). The earlier manifest's
`0129afad` and the signed-off `62d066ed` have identical Git trees.
The driver runs both new readers against the previous owning reader on all
18 HTTP/1 cases, six processes per reader and case. The table shows
`buffered` relative to the previous reader. Each cell is a paired median.
The two executables can differ in file residency, so small process RSS
changes between revisions need the same caution as the external scores.

| Platform | Input | Time | Instructions | Peak RSS |
| --- | --- | ---: | ---: | ---: |
| Linux amd64 | Intact | −0.80% | −2.78% | −0.49% |
| Linux amd64 | 32 bytes | −0.74% | −0.99% | −0.11% |
| Linux amd64 | 8 bytes | −2.88% | −6.14% | −0.23% |
| macOS arm64 | Intact | −6.38% | −6.77% | 0.00% |
| macOS arm64 | 32 bytes | −1.56% | −5.50% | 0.00% |
| macOS arm64 | 8 bytes | −7.75% | −10.15% | 0.00% |

On [Linux](linux-amd64/pair/scoreboard.tsv) the buffered reader executed
fewer instructions on all 18 inputs and ran faster on 16. The short
106-byte response took 6.5% more time at 32 bytes per chunk and 0.4%
more at 8 bytes. On [macOS](macos-arm64/pair/scoreboard.tsv) all 18 cases had lower
paired median time and instruction counts. The original owning path
remains available for independently owned indexes. Its time improved
on 11 of 18 Linux cases and 9 of 18 macOS cases. On the Mac it used
0.2–0.7% more peak RSS across the 18 cases than the earlier binary.

## Holding 4,096 independent response heads

The [Linux memory diagnostic](retained/) gives every live head its own
wire bytes and verifies every offset, value, status, version and connection
preference before releasing storage. An additional httparse control
pre-sizes its vector to the exact field count and uses 16-bit offsets.
Each run starts a new Native Image process. Eight rotating, reversed
pairs per input compare the same four readers within one binary.

| Retained representation | Index bytes per fragmented head | With table entry | Intact peak KiB | 32-byte peak KiB | 8-byte peak KiB |
| --- | ---: | ---: | ---: | ---: | ---: |
| Owning parser | 800 | 872 | 16,052 | 17,204 | 17,204 |
| Buffered then detached | 520 | 592 | 16,052 | 16,052 | 16,052 |
| Buffered then packed | 455 | 503 | 15,668 | 15,668 | 15,668 |
| Pre-sized httparse | 520 | 568 | 16,052 | 16,052 | 16,052 |

The [allocation diagnostic](retained/allocated.tsv) counts requested Rust
layouts, excluding allocator rounding, input storage and stack space.
Each buffered parser reserves 800 bytes in place, including for short
heads. The probe checks for zero allocator activity through completion.
Detaching or packing a 65-field head then allocates once. Each packed
field stores four 14-bit endpoints. The end of every field precedes
the final CRLF, including on a head exactly 16 KiB long.

The [process measurements](retained/peak.tsv) show an 8.9% lower median
peak for packed fragmented heads than for the owning parser, and 2.4%
lower than pre-sized httparse on all three inputs. Separate processes
read Linux smaps with all heads live. For 8-byte fragments the packed
reader used 9,816 KiB of anonymous RSS versus 11,318 for the owning
reader and 10,068 for httparse. Differences between a live smaps reading
and the kernel's process high-water counter can reflect accounting
granularity. Compare like counters across readers.

Packing adds work. Compared with detaching, packing and checking every
field took 3.8% longer intact, 3.3% longer at 32 bytes and 1.7% longer
at 8 bytes. Intact parsing plus verification took 3.17 ms for the packed
reader and 2.79 ms for pre-sized httparse across the 4,096 heads.
The diagnostic timings include allocation instrumentation.
`parse_ns` covers table allocation and parsing, and `parse_verify_ns`
also covers verification. The verification code differs across libraries.
These timings only inform the TruffleData storage choice. Neither
retention nor packing takes place in the single-head benchmark.

## Reproduction

Use the [HTTP instructions](../../http/) to extract the pinned corpus
and build `static-only`, `head-probe` and `http-fixed-profile`. The
captures use GraalVM CE 25.7.0-dev+2.1, `-O2`, no PGO and the repository
Rust toolchain. Preparation compares full summaries across readers.
The timed HTTP/1 checksum is zero after black-boxing the parsed head.
One native call processes all prefixes of one head.

Run the [Linux](../../../tools/bench/fixed_work.py) or
[macOS](../../../tools/bench/darwin_work.py) driver with
`--forks 12 --case large-1821 --case large-32 --case large-8` and the
revision in this directory. Linux used CPU 12 and user-mode instructions.
[Sibling 36](linux-amd64/sibling.txt.gz) was at least 98% idle at each
two-second sample. macOS used task instructions with both worker services
stopped. The JSON manifests list the exact inputs and hashes. Paths and
hostnames are normalized. Both original and normalized sample digests
are recorded.

Each primary capture has separate profile builds with frame pointers,
JFR and native memory tracking. The [Linux profiles](linux-amd64/http/profiles.json.gz)
and [macOS profiles](macos-arm64/http/profiles.json.gz) cover both readers
and httparse on all three cases. Diagnostic processes are excluded from
the score stream. Both platforms had zero unknown leaf samples.
The macOS Native Image build warned that `-g` is unsupported on that host.
The diagnostic binary kept its local symbols and frame pointers.
For the buffered reader at 32 bytes, 66% of cycle samples landed in
the AVX2 header block parser and 14% in the scalar header parser.
Run the matching `fixed_profile.py` or `darwin_profile.py`
with one `--cell GROUP=ENGINE` per reader and input. To reproduce the
additional inline control, apply its patch to `0079f29f` in a separate
checkout before building and use `httparse-inline` as the control label.
Run [probe.py](probe.py)
with `--cpu 12 --pairs 12` for Linux residency snapshots.

For the retention experiment use a separate copy of the prepared HTTP
tree at the [retention revision](retained/REVISION). Run these commands
from the repository root on Linux. The build script adds an instrumented
entry point to the disposable copy.

```sh
results="$PWD/benchmarks/results/http-buffered-20261229"
work=$(mktemp -d)
python3 benchmarks/http/stage_capacity.py "$work"
cp -R benchmarks/http/inputs "$work/4/benchmarks/http/"
bash "$results/retained/build-held.sh" "$work/4/benchmarks/http"
cd "$work/4/benchmarks/http"
python3 "$results/retained/measure.py" >peak.tsv
```

Render the cards from the repository root. The HTTP overlay preserves
the original JSON and protobuf measurements and carries the HTTP reader,
revision and fork count into each output table.

```sh
python3 tools/bench/plot_highlights.py benchmarks/results/close-248-20261229 \
  docs/images/myna-0.31.0 --http-results benchmarks/results/http-buffered-20261229 \
  --measured 2026-12-29 --label 'Myna 0.31.0'
```
