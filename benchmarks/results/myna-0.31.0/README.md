# Native Image on Linux amd64 and macOS arm64 · December 29, 2026

[TruffleData `ee3687c9`](https://github.com/elide-dev/truffledata/commit/ee3687c9363600cb3457d06d4da6a08fd6ed00fe)
used the [Myna 0.31.0 release commit](https://github.com/elide-dev/myna/commit/976b049acd8d6cf4455ba26c37de65c3072d3ee2).
The signed [0.31.0 source archive](https://github.com/elide-dev/myna/releases/download/v0.31.0/myna-source-0.31.0.tar.gz)
matches the measured source tree across all 762 files and their executable bits.
Its SHA-256 is `3b55030c35cf8d57ddbb3acb1a489cd9ebd3beb77929e222b04eeec5d0152802`.

The [current README cards](../close-248-20261229/) follow the
[static plan update](../json-248-20261229/). The tables below preserve
the original comparison.

This was one short confirmation run per host. It measures the updated stack
against the controls below. A [separate version check](version-check/)
compared Myna 0.31.0 with 0.30.0 and found no consistent speedup.
The HTTP parser uses its own Rust implementation and has no Myna dependency.

| Host | Protobuf | JSON | HTTP/1 | Scored processes | Chart data |
| --- | --- | --- | --- | ---: | --- |
| Linux amd64 · Threadripper PRO 9965WX | [19 cases](linux-amd64/protobuf/scoreboard.tsv) | [3 cases](linux-amd64/json/scoreboard.tsv) | [3 cases](linux-amd64/http/scoreboard.tsv) | 320 | [Medians and ranges](https://github.com/elide-dev/truffledata/blob/3990ab812843040296099c74913555cad1abaa9b/docs/images/myna-0.31.0/linux-amd64/measurements.tsv) |
| macOS arm64 · M5 Ultra | [19 cases](macos-arm64/protobuf/scoreboard.tsv) | [3 cases](macos-arm64/json/scoreboard.tsv) | [3 cases](macos-arm64/http/scoreboard.tsv) | 316 | [Medians and ranges](https://github.com/elide-dev/truffledata/blob/3990ab812843040296099c74913555cad1abaa9b/docs/images/myna-0.31.0/macos-arm64/measurements.tsv) |

## Reading the results

Each engine ran in four fresh processes per case. The driver rotated the
starting position and reversed each successive pair. Input, work count
and expected checksum stayed fixed within each comparison. Smoke checks
ran separately. The measured loop excludes setup and warmup, includes any
GC during the work and reports wall time and instructions per item. Peak
RSS covers the process lifetime, including startup, images, fixtures and
warmup. The bars show independent process medians with min–max whiskers.

For each fork the driver divides the TruffleData reading by its paired
control reading. The speedup is the reciprocal of the median ratio.
Instruction and peak RSS changes use the same paired ratios. Four pairs
give an observed range with limited precision. A neutral badge indicates
that the range includes parity or that the displayed result rounds to parity.

- **Protobuf.** The same [preselected readers](../../../tools/bench/fixed_work.py)
  ran on both hosts with every original control. Ordinary decode uses the
  generated static plan. Large decode uses an owning slab over prepared
  native input, compared with stock heap input. Consumption uses generated
  typed getters and one host call per message. These cases exercise
  `google.protobuf.Type`. The repeated UTF-8 input repeats an eight-byte
  block. Varied text keeps the byte count and scalar widths and exercises
  the general decoder. The full-message row in the README uses `full-resident`.
- **Planning.** Each operation opens a plan and decodes and reads one
  record. Both paths use TruffleData. Build-time generation happens outside
  this operation. Both plans reduced all three medians on both hosts when
  generated at build time. Reusing an already-open plan is a different workload.
- **JSON.** The typed projection reads selected members. Ingest includes
  parsing. Retained reads use a compiled loop over prepared documents. For
  each chart row we keep the fastest external control by median wall time
  for all three metrics. Projected ingest beat every measured control in
  every pair on all three metrics. Retained reads used 7.8% more peak RSS
  than Jackson tree on Linux and 16.1% more on macOS. The macOS image
  reported `simdjson-java` unavailable, leaving six external ingest controls
  on that host and seven on Linux.
- **HTTP/1.** The 1,821-byte response head arrives intact or in 32-byte
  or 8-byte fragments. The TruffleData parser resumes after each fragment.
  The httparse driver parses each growing prefix from the beginning. The
  Rust preparation step checks spans, status, consumed length, headers
  and connection policy. Each timed replay includes one native call and
  excludes networking, bodies and the Java snapshot API. The 8-byte case
  used 6.6% more peak RSS on Linux and 0.5% more on macOS.

### Protobuf exceptions

The [Linux](linux-amd64/protobuf/winners.tsv) and
[macOS](macos-arm64/protobuf/winners.tsv) results each have 18 of 19 cases
where one reader beat every control on all three paired medians. Each total
includes the internal plan-opening comparison.

| Exception | Time per message | Instructions per message | Process peak RSS |
| --- | ---: | ---: | ---: |
| Linux · 16 B ASCII | 23.4% lower | 16.7% fewer | 0.04% higher |
| macOS · 4 KiB ASCII | 17.9% higher | 38.5% more | 1.2% lower |

The Linux peak RSS ratios ranged from 0.9952 to 1.0032. On macOS, stock
won all four 4 KiB ASCII timing and instruction comparisons. The extra
[diagnostic profile](macos-arm64/protobuf/profiles.json.gz) attributed 281
self samples to `GeneratedInput.asciiEnd`. The
[earlier Apple silicon run](../arm64-protobuf-close-20261229/) used a
different decoder revision. The measurements cannot isolate the cause of
the change.

## Capture and reproduction

Both builds used Elide GraalVM CE 25.7.0-elide.16 at `-O2` without PGO.
The Linux JSON image targets x86-64-v3. The Linux protobuf image and both
macOS Java comparisons target compatibility. The Linux runner pinned CPU
12 with the performance governor. [Preflight](linux-amd64/idle.txt.gz)
showed both logical CPUs idle. [Concurrent samples](linux-amd64/coupling.txt.gz)
showed sibling 36 at least 99% idle. Linux counts user-mode instructions.
GitHub Actions and BuildBuddy were off during the macOS captures and were
restored afterwards. Darwin counts task instructions including system work
without CPU pinning. Compare each reader to the controls on its own host.

Follow the [Linux](../../../docs/BENCHMARKS.md#fixed-work-json-protobuf-and-http-comparisons)
and [Apple silicon](../../../docs/BENCHMARKS.md#apple-silicon-companion)
build instructions. Use the four-slot HTTP parser. The macOS HTTP score
and profile images came from the [earlier build](../arm64-followup-20261229/),
after checking its staged sources against this revision. The Linux HTTP
images were rebuilt. Run these commands from the repository root with a
fresh output directory for each suite. Use the matching revision for the
built images. Add `--smoke` with a separate output path for preflight.

```bash
rev=ee3687c9363600cb3457d06d4da6a08fd6ed00fe
if [[ $(uname) == Darwin ]]; then
  runner=(python3 tools/bench/darwin_work.py)
else
  runner=(python3 tools/bench/fixed_work.py --cpu 12 --perf /opt/elide-perf/perf)
fi
runner+=(--images images --revision "$rev" --forks 4)
"${runner[@]}" --suite protobuf --protobuf-confirmation --output runs/protobuf
"${runner[@]}" --case json-generic-ingest --case json-generic-peak \
  --case json-generic-plan-open --output runs/json
"${runner[@]}" --case large-1821 --case large-32 --case large-8 --output runs/http
```

Each suite contains `manifest.json` with the host, work counts, reader set,
binary hashes and revision, `complete.json`, raw `samples.jsonl.gz`, all
pairwise comparisons in `summary.json.gz`, and the driver's TSV reports.
The scoreboard selects the closest rival separately for each metric.
The charts keep a single comparison reader per workload.

### Diagnostic visibility

The [Linux profiler](../../../tools/bench/fixed_profile.py) and
[macOS profiler](../../../tools/bench/darwin_profile.py) ran separately
with symbols, frame pointers, JFR and native memory tracking. Both sides
of all nine chart rows were profiled. Linux recorded 14,282 samples with
zero unresolved leaves in 18 profiles. The 20 macOS profiles included
the extra ASCII comparison and recorded 15,149 samples with 63 unresolved
leaves. Each `profiles.json.gz` stores the diagnostic summary, hot methods,
binary and harness hashes, and the SHA-256 of the uncompressed scored
samples. The [Linux JSON plan profiles](linux-amd64/json/plan-open/profiles.json.gz)
were collected separately. Diagnostic replays never enter the scores.

### Render the cards

For the original nine-row layout, use the [renderer at the time of capture](https://github.com/elide-dev/truffledata/tree/3990ab812843040296099c74913555cad1abaa9b)
and run these commands from that checkout in a Python virtual environment. The renderer
validates the process order, work counts, checksums and counters, and
recomputes every paired summary before rendering the light and dark SVGs.

```bash
python3 -m pip install fonttools==4.68.0 brotli==1.2.1
python3 tools/bench/plot_highlights.py benchmarks/results/myna-0.31.0 \
  build/original-myna-cards --measured 2026-12-29 --label 'Myna 0.31.0'
```
