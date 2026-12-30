# Native Image comparisons after the static JSON plan update

This capture used a single revision across JSON, protobuf and HTTP on
both platforms. The [README](../../../README.md#performance) keeps the
JSON and protobuf results and uses a [later HTTP comparison](../http-buffered-20261229/).
The captures below ran on
December 29, 2026 Pacific time with Myna 0.31.0. The HTTP parser is Rust
and has no Myna dependency.

| Platform | Protobuf | JSON | HTTP/1 | Scored processes | Cases ahead on all three paired medians |
| --- | --- | --- | --- | ---: | ---: |
| Linux amd64 · Threadripper PRO 9965WX | [19 cases](linux-amd64/protobuf/winners.tsv) | [3 cases](linux-amd64/json/winners.tsv) | [3 cases](linux-amd64/http/winners.tsv) | 328 | 23/25 |
| macOS arm64 · M5 Ultra | [19 cases](macos-arm64/protobuf/winners.tsv) | [3 cases](macos-arm64/json/winners.tsv) | [3 cases](macos-arm64/http/winners.tsv) | 324 | 25/25 |

A case counts only when **one reader** beats every control in that case
on wall time, retired instructions and peak RSS. The totals include two
internal comparisons of build-time and runtime plan opening. The external
controls measured the same inputs and outputs. The tables distinguish
wins in all four pairs from wins on the median. Four pairs give a limited
estimate, particularly for a difference of a few pages.

## Retained JSON

The [original capture](../json-248-20261229/) showed a process peak above
Jackson of 8.4% on Linux and 16.2% on macOS. Both readers retained 32
documents. The gap appeared during compilation. On macOS, the old
projection expanded to 954 nodes in tier one and 987 in the last tier.
The new guest reader uses a host call in tier one, then specializes the
projection in the last tier. Preparing the field metadata from the static
plan reduced the corresponding graphs to 207 and 808 nodes.

| Reader vs Jackson tree | Linux time | Instructions | Peak RSS | macOS time | Instructions | Peak RSS |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| One host call per document | 4.30× faster | −60.4% | −9.5% | 3.33× faster | −66.2% | −16.5% |
| Compiled guest field reads | 11.68× faster | −85.7% | +0.3% | 11.31× faster | −90.7% | +3.2% |

Both rows use the same checked [typed projection](../../comparison/JsonComparison.java)
and compiled outer loop. The host version keeps a call per document,
as Jackson and DSL-JSON do. Both resolve ordinal paths, metadata and
schema identities before binding. The guest version specializes the
field reads. Its extra compilation still costs memory. The host version
beat all five tree controls on every metric in every pair. At ingest the
projected reader beat all seven Linux controls and all six macOS controls
in all pairs. The macOS image reported simdjson-java unavailable.

The direct before/after comparisons below use the same reader on each
side, except for the new host projection, which is compared with the
previous guest projection. Values are changes in cost. Negative is
better. Linux uses [matched staging](linux-amd64/matched/pair/scoreboard.tsv)
for this table. macOS uses the [paired runs](macos-arm64/pair/scoreboard.tsv).

| Work | Linux time | Instructions | Peak RSS | macOS time | Instructions | Peak RSS |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| JSON retained guest | −14.9% | −18.6% | −9.5% | −15.2% | −21.8% | −10.7% |
| JSON retained host | +124.6% | +126.4% | −23.4% | +186.7% | +183.7% | −27.7% |
| Protobuf 4 KiB ASCII | ~0% | ~0% | −0.2% | −28.2% | −40.8% | −0.1% |
| HTTP 32-byte chunks | −7.2% | −4.0% | −5.4% | −18.6% | −13.5% | −1.6% |
| HTTP 8-byte chunks | −5.8% | −2.3% | −5.5% | −6.6% | −7.3% | −1.6% |

There is a reuse tradeoff. Projected JSON ingest took 4.2% longer in the
Linux matched run, 1.1% longer in the [initial Linux run](linux-amd64/pair/scoreboard.tsv)
and 3.0% longer on macOS. Only the matched Linux time range excluded parity.
Instructions per document fell by 0.3% on Linux and 0.2% on macOS.

## Protobuf and planning

Both hosts led on all three paired medians in 19 of 19 cases. Linux
full-resident, full-heap and the 16- and 256-byte ASCII cases include
individual RSS losses. AArch64 now takes the JDK UTF-8 path for an
ASCII prefix without pre-scanning the entire string. Replacement
characters still trigger strict validation. The x86-64 scanner remains
in place. See the [reader selection and control definitions](../myna-0.31.0/#reading-the-results).
Both static plans beat runtime binding in all pairs. Opening includes a
decode and one read. Image generation happens before the benchmark.

## HTTP memory

The 1,821-byte response contains 65 fields. The parser keeps four inline.
It now requests exactly 65 spans for a complete block or reserves the
100-field limit when growing a partial block. This takes 520 or 800 bytes
of span capacity in this case. Previously the vector could grow to 128
spans, or 1,024 bytes. A shorter fragmented head with more than four
fields can reserve more than before. The driver verifies spans and
connection policy, then replays all prefixes through one native call.

The Linux 32- and 8-byte cases were both 0.11% above httparse by paired
median peak RSS. A [12-pair repeat](linux-amd64/matched/http/scoreboard.tsv)
on tmpfs gave a 0.03% advantage at 32 bytes and exact median parity at
8 bytes and for the intact response. All three ranges crossed parity.
There is no consistent Linux RSS lead. macOS had lower peak RSS in all
four pairs on each input.

A [separate experiment](scratch32/headers.patch) reduced the intermediate
header buffer from 101 to 32 slots and resumed parsing when full.
[Linux](scratch32/linux-amd64/scoreboard.tsv) still measured about 0.03%
higher peak RSS for the two fragmented inputs over eight pairs.
[macOS](scratch32/macos-arm64/scoreboard.tsv) retained a small lead.
We kept the original scratch buffer. The trial did not establish a
consistent RSS improvement and added work on fragmented input.

## Measurement and reproduction

The score files use four fresh processes per engine and case, with
rotating and reversed order. Smoke and profiling runs are separate.
Every scored row has the expected checksum and work count. Wall time
and instructions cover the measured loop after warmup. Peak RSS spans
the whole process. The bars show medians of the raw values and whiskers
show their range. Badges use the median of the four reader/control ratios,
inverted for speedup. Each JSON row uses the fastest external reader by
median wall time as its control for all three metrics.

Linux pinned to CPU 12. Sibling 36 was idle throughout the
[monitored capture](linux-amd64/coupling.txt.gz). The two Mac workers
were stopped during measurement. Linux uses user-mode retired instructions
and macOS uses task instructions. Compare within a platform.

The [paired driver](pair.py) checks the earlier images by digest. On Linux
the baseline was copied locally and the candidate transferred from the
build host. [Loop-exit samples](linux-amd64/matched/disk.jsonl.gz) showed
41,744 vs 57,940 KiB file RSS for the old and new guest projections.
Anonymous RSS fell from 19,188 to 13,668 KiB. Comparing absolute RSS
across those files confounds placement with implementation. A second
run copied both images to a fresh tmpfs directory, verified hashes and
repeated the paired driver. [Matched samples](linux-amd64/matched/tmpfs.jsonl.gz)
showed 19,196 vs 13,668 KiB anonymous RSS. Each README comparison uses
the original same-executable campaign against its own controls.

Diagnostic replays used separate symbol-rich binaries, JFR and Native
Memory Tracking. The six profile summaries record sample attribution,
binary hashes and linkage to the source scores. Linux perf collected
12,540 samples with no unknown leaves across [protobuf](linux-amd64/protobuf/profiles.json.gz),
[JSON](linux-amd64/json/profiles.json.gz) and [HTTP](linux-amd64/http/profiles.json.gz).
macOS collected 16,700 samples with 71 unknown leaves across
[protobuf](macos-arm64/protobuf/profiles.json.gz),
[JSON](macos-arm64/json/profiles.json.gz) and [HTTP](macos-arm64/http/profiles.json.gz).
The portable copies shorten paths and replace hostnames with platform
names. Each manifest retains both the original and portable sample hashes.

The DCO sign-off changed commit IDs after measurement. Each listed pair
has the same Git tree. The manifests preserve the measured IDs.

| Source | Measured ID | Signed commit |
| --- | --- | --- |
| Protobuf and HTTP baseline | `ee3687c9` | [`0205ebcb`](https://github.com/elide-dev/truffledata/commit/0205ebcb98f0bb5f59276e6d1780d4ad078893d8) |
| JSON baseline | `7f1f36c9` | [`3990ab81`](https://github.com/elide-dev/truffledata/commit/3990ab812843040296099c74913555cad1abaa9b) |
| Updated readers | `0129afad` | [`62d066ed`](https://github.com/elide-dev/truffledata/commit/62d066ed1a7172ba3a5674e1e9d1edd7ba94156d) |

Follow the [platform build instructions](../../../docs/BENCHMARKS.md).
For a before/after run place the previous binaries in `before/`, the
updated ones in `images/` and the Linux HTTP binary in
`benchmarks/http/static-only`. On macOS place `darwin_counters` in both
directories. Copy `pair.py` to the checkout root, record the tested commit
in `REVISION` and run `python3 -B pair.py`. Use a fresh output directory.
Regenerate the cards and validate the score stream with

```sh
python3 tools/bench/plot_highlights.py benchmarks/results/close-248-20261229 \
  docs/images/myna-0.31.0 --measured 2026-12-29 --label 'Myna 0.31.0'
```
