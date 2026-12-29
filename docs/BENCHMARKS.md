# Continuous Native Image benchmarks

The [CodSpeed workflow](../.github/workflows/benchmarks.yml) checks every
main push and pull request. Hosted Linux builds the simulation image, runs
the driver tests, correctness smoke and native JIT gates, and stages the
checked binaries and debug symbols. BuildBuddy can compile the images.
Only the following dedicated machines collect scores.

| Runner | Measurements |
| --- | --- |
| `linux-amd64-hwbench` | Plan wall time and Java heap, CPU simulation, process memory, weekly and manual payload comparisons |
| `macos-arm64-hwbench` | Plan wall time and Java heap after a local arm64 build and 90-second cooldown |

Persistent runners accept pull requests only from owners, members and
collaborators with branches in this repository. Forks run the hosted checks.
Linux restores executable permissions and regenerates the process-memory
configuration for the local checkout. Before running the images, the drivers
verify the target, revision, source digest, case manifest and executable
hashes. Each host uploads its own `codspeed-<runner label>` artifact for 14 days.

The simulation suite has 66 stable identities in
[cases.json](../benchmarks/cases.json). Executable workloads live in
[SimulationBenchmark.java](../benchmarks/src/main/java/dev/elide/truffledata/bench/SimulationBenchmark.java).
The Linux amd64 image uses the pinned GraalVM and LLVM toolchains, native
region hooks and GitHub OIDC for CodSpeed. The generated Protobuf accessor
and JDBC proxy reachability settings are specific to the fixtures.

Simulation measures AOT/interpreter instruction cost, **not warmed guest JIT
performance**, database latency, throughput, or elapsed time. Guest compilation
is disabled explicitly. The separate JVM compiled-code and allocation gates
remain authoritative for specialization, constant folding and allocation budgets.
JMH remains available for JVM diagnostics.

## Workloads and boundaries

| Cases | Work included |
| --- | --- |
| Required, nullable and wide-projection batch reads | Read 256 retained rows; 50% nulls; project one of 16 columns in the wide case |
| Static required/mixed/exact-length reads | Cached adopted Truffle nodes over primitive properties, mixed fields and known four-code-unit strings |
| Dynamic required reads | Live object access with contract validation |
| Interop member/ordinal reads | Adopted cached interop dispatch for guest-style access |
| Narrow/wide batch ingestion | Normalize, validate and materialize 256 × 1 or 256 × 16 cells |
| Static mixed ingestion | Materialize 256 four-field records, including nullable integers |
| Retained row views | Allocate 256 escaping row views |
| Generated Protobuf batch/static | Snapshot 256 nested generated messages with two repeated field records each; consume names |
| Protobuf wire/static | Decode the same bytes as DynamicMessage, snapshot and consume names |
| RPC payloads | Bind service plans, decode heap or direct requests as specified in the manifest, retain a 64 KiB unknown field, dispatch, read, and encode. Stock direct controls use generated Int32Value and CodedOutputStream. Each case measures a separate operation. |
| Arrow IPC | Twelve cases covering checked decode with four projected IDs, decode plus a complete typed scan, and retained batch encoding. Each iteration processes one 256-row stream. |
| JSON validation and compact output | Check a whole UTF-8 document in a reusable session or decode, write compact UTF-8 into a reusable array, verify output and close. Image-only |
| MySQL/Postgres fixture batch/static | Bind, execute fixture, normalize Java Integer/null, validate signed/unsigned int32 contracts, ingest four fields, sum IDs and close cursor resources |
| JSON generic Gson tree/Java export/interop/snapshot | Parse 256 mixed documents with Gson's tree parser, or decode them with simdjson and export through `JavaSink`, read through adopted cached interop, or snapshot then read; consume ten members and release native storage. Image-only |
| Static-plan decode/read and retained-read | Seven formats, two checksum-matched stages per format. See the build-time plan matrix below. |
| YAML generic Java export/interop/typed/snapshot | Parse 256 prepared YAML documents through the native parser, materialize or read the result, validate its checksum and release native storage. Image-only |

Each region performs **eight iterations of 256 rows/messages**. Schemas, layouts,
input data, descriptors, call targets and four warmup iterations are prepared
outside measurement. Each case runs in its own process. The region includes the
Java callback, loop, checksum validation and volatile sinks; allocation cases
use escaping sinks deliberately. GC during the region is included. Reports are
full-region costs; results.json also records instructions per input row/message
(not per cell).

Checksums are independently declared in the manifest and enforced by both Java
and the measurement driver. The driver requires exactly one positive instruction
count per named region, ignoring startup/warmup/shutdown. It fails on missing or
duplicate regions, wrong runner mode, changed prepared binaries, and mismatched
work sizes/checksums. Native hooks independently reject uninstrumented execution
when measurement is requested.

The simulation executable retains symbols but strips DWARF unsupported by the
simulator; its Bazel action checks that the machine-code section is byte-identical
to the original image. CI retains separate debug symbols, logs, the prepared
binary's SHA-256/commit identity, summary and raw profiles for 14 days.

### Arrow IPC simulation

[ArrowWorkload](../benchmarks/src/main/java/dev/elide/truffledata/bench/ArrowWorkload.java)
builds one uncompressed stream before warmup. The fixed columns are signed 64-bit IDs,
Float64 values, packed booleans and UTF-8 labels. `ascii` uses short ASCII labels.
`mixed` combines multilingual labels with independent null patterns for values,
flags and text. The long labels in `long` repeat a multilingual prefix 48 times.
In `varied`, each label starts with a unique CJK character followed by 384 seeded
random code points spanning all four UTF-8 widths. This tests long labels without
a shared prefix. The fixture hash pins the input bytes for each identity.

| Name suffix | Measured work |
|---|---|
| `-decode` | Validate and borrow the batch, read four projected IDs and close |
| `-scan` | Include the decode work and hash every row, including raw double bits, nulls and materialized Java strings |
| `-encode` | Encode a retained batch into reusable heap storage, check the byte count and verify that the end marker was written |

Every region covers eight streams or 2,048 input rows. The encoder checks the entire
last output against the fixture after leaving the region. The driver records simulated
instructions per input row. All twelve cases also run in the process memory lane
with the `process-arrow-` prefix. That lane includes startup, fixture generation,
warmup, the selected operation and shutdown. Only the encode cases prepare a
retained batch and an output buffer.

Use `bazelisk test //benchmarks:arrow_simulation_smoke` to check the fixtures,
checksums and inventory on the JVM. See the [paired comparison](../benchmarks/comparison/arrow/README.md)
for a separate CodSpeed wall-time run and peak RSS against Arrow Java. Those
host-dependent timings stay out of the continuous simulation results.

## Elapsed driver baselines

The original four CodSpeed JDBC cases remain driver-boundary mocks. A separate
[JMH suite](../benchmarks/jdbc/src/main/java/dev/elide/truffledata/bench/jdbc/JdbcPipelineBenchmark.java)
now compares real SQLite, MySQL and PostgreSQL drivers. Each driver has six cases:

| Cases | Measured boundary |
| --- | --- |
| `plainQueryRetain`, `batchQueryRetain`, `staticQueryRetain` | Prepare/bind/execute, decode/validate, retain 256 immutable rows, close cursor resources, then checksum all four fields |
| `plainRetainedRead`, `batchRetainedRead`, `staticRetainedRead` | Checksum the same retained rows, with database work and materialization excluded |

The dataset identity is `jdbc-retained-four-field-v1`: 256 rows, required signed INT32
IDs 1000–1255, 50% nullable INT32 values (twice the even row ordinal), an exact
four-code-unit string, and booleans true every third row. The checksum is 322262.
Every invocation checks it. The plain baseline stores immutable Java records and
validates the same nullity, width, string length, boolean domain and row count. It
uses JDBC directly with the same forward-only/streaming/fetch/timeout policies,
including MySQL's raw integer boolean check. All variants retain their output beyond
result-set close; escaping output storage is included in query-case allocation.
The plain retained-read baseline is direct Java access, not guest host-object interop.

Schema/layout creation, database seeding, and initial retained outputs happen outside
measurement. Both Truffle read call targets must demonstrate compiled execution in
trial setup; interpreter-only runs fail. Compilation failures/performance warnings are
errors, and the compiler graph budget is 10,000 nodes. Normal JMH warmup still runs afterward.
Default timing uses three JVM forks, five one-second warmups and eight one-second
measurements. Scores and GC allocation are normalized **per row**, not per query or
field. JMH/GC harness cost, volatile output publication, checksum checks and Truffle
call-target entry remain included. Strict diagnostic mode is rejected for timing.

Run a local elapsed-time experiment with the Bazel-provided host JVM:

```sh
tools/bench/jdbc.sh sqlite
# Uses TRUFFLEDATA_MYSQL_URL or TRUFFLEDATA_POSTGRESQL_URL:
tools/bench/jdbc.sh mysql
tools/bench/jdbc.sh postgresql
```

Optional trailing arguments override JMH timing/fork settings. Results must still
contain all six cases for the selected driver with elapsed and allocation metrics.
The runner writes JSON results, raw JMH logs, commit/dirty state, source SHA-256 and
machine metadata to `build/reports/jmh/<driver>/run.XXXXXX/` (a new directory for each run). Logs include driver/server versions,
dataset identity and checksum. It does not print connection URLs or credentials.
Avoid unrelated CPU/database work while measuring. These are local elapsed timings;
network/server effects belong in the query cases and do not imply guest-language
throughput improvements across other workloads.

`//benchmarks/jdbc:smoke` checks SQLite in ordinary CI. The reusable service job and
`tools/integration/run.sh` also run `//benchmarks/jdbc:drivers_smoke` for MySQL and
PostgreSQL. All smoke cases require compiled Truffle reads and correct outputs, but
their one short, non-forked measurement is **not performance evidence** and does not
gate noisy wall-clock scores. CodSpeed's 24 stable AOT/interpreter identities remain
separate from these elapsed-time experiments.

Changes to work size, dataset, representation or measured boundary need new
benchmark identities. CodSpeed tracks instruction regressions; no absolute
instruction budget is invented before collecting history. Existing deterministic
JIT/allocation budgets still fail CI independently.

## Running

- Run `bazel test //benchmarks:simulation_smoke //benchmarks:arrow_simulation_smoke`
  for JVM checks, including all twelve Arrow cases over the JVM FFM backend.
  The Native Image smoke exercises the entire inventory using statically linked kernels.
- Prepare native image, including from macOS via RBE:
  `python3 tools/bench/bench.py prepare`.
- Native smoke on Linux amd64: `python3 tools/bench/bench.py smoke`.
- Within CodSpeed simulation: `python3 tools/bench/bench.py run`.

The runner never falls back to elapsed timing or an uninstrumented run.

## Initial SQLite elapsed baseline

The clean `dc12d6565090e423248caa109dc01dbdaa3ad23f` experiment on macOS arm64
used the default three forks, five warmups and eight measurement iterations per fork,
with SQLite JDBC 3.53.4.0 / SQLite 3.53.4 and the Bazel host JVM 25.0.4.1.1.
[Raw JMH samples](../benchmarks/results/sqlite-dc12d65/results.json) and
[environment/source identity](../benchmarks/results/sqlite-dc12d65/environment.json)
are retained. All six cases passed checksums and compiled-read admission.

| Boundary | Plain JDBC records | Batch rows | Static rows |
| --- | ---: | ---: | ---: |
| Query + retained output, ns/row | 401.83 ± 26.28 | 379.46 ± 2.20 | 388.61 ± 3.35 |
| Query + retained output, allocated bytes/row | 194.35 | 231.47 | 268.43 |
| Retained read, ns/row | 1.00 ± 0.06 | 2.77 ± 0.08 | 1.26 ± 0.06 |
| Retained read, allocated bytes/row | approximately 0 | 0.188 | 0.188 |

Errors are JMH's reported 99.9% confidence intervals, not bounds on other machines
or workloads. Query intervals overlap; this run does not establish a query speedup.
Batch/static query allocation exceeds the plain baseline by approximately 19%/38%.
Direct Java retained reads are fastest here. The Truffle retained-read allocation
includes call-target entry and result boxing amortized over 256 rows; it must not be
advertised as zero allocation. These results identify optimization work, not a
production performance certification. Server-driver elapsed experiments and broader
payload/projection distributions remain outstanding.

### Direct static ingestion follow-up

A clean `9debf6b` run repeated `staticQueryRetain` alone with the same benchmark source,
dataset, machine, JVM, three forks and 24 measured samples. [Raw samples](../benchmarks/results/sqlite-static-9debf6b/results.json)
and [environment](../benchmarks/results/sqlite-static-9debf6b/environment.json) are retained.
Direct static ingestion measured 236.53 bytes/row versus the earlier 268.43, approximately
32 bytes/row (12%) less. It removes the temporary four-element row array and combines
payload accounting into one traversal. Query timing was 381.69 ± 3.28 ns/row; these
separate sequential runs do not establish a general throughput improvement. Allocation
still exceeds the plain-record baseline, and the other five cases were not remeasured.

### Host cleanup serialization follow-up

The clean `f6c51c7` static-query run used the same dataset, benchmark source, machine,
JVM and default three forks/24 samples. [Raw samples](../benchmarks/results/sqlite-host-close-f6c51c7/results.json)
and [environment](../benchmarks/results/sqlite-host-close-f6c51c7/environment.json)
are retained. Cursor operation serialization measured 387.32 ± 4.37 ns/row and
236.53 allocated bytes/row. The prior direct-ingestion run was 381.69 ± 3.28 ns/row;
the timing intervals overlap and allocation is effectively unchanged. This does not
establish a general absence of lock overhead; retained guest reads do not acquire the
cursor monitor. No other elapsed cases were remeasured in this follow-up.

## SVM stock-library comparisons

For interpreter, final-tier JIT and allocation comparisons with protobuf Java and
MySQL/Postgres decoder functions, see [the small comparison suite](COMPARISON_BENCHMARKS.md).

## Fixed-work JSON, protobuf and HTTP comparisons

[The Linux runner](../tools/bench/fixed_work.py) measures one Native Image
engine per process. It needs Python 3.11+, GNU time and a working hardware
`perf stat -e instructions:u` with FIFO control. Use an allowed quiet CPU,
check its SMT sibling, and keep builds and concurrent measurements off the
host during capture. The runner pins the process and records the sibling list,
governor, load, revision and hashes. Pinning does not reserve the core.

Build the two Linux amd64 images together. For a separate measurement host,
copy the two executables into a directory there and supply it with `--images`.
Build HTTP on the target with the pinned Rust and GraalVM CE toolchains.
See [HTTP preparation](../benchmarks/http/README.md#isolate-a-parser-in-native-image)
for the pinned Bemo sources and offline extraction option.

```sh
bazelisk build //benchmarks/comparison:json_svm_v3 //benchmarks/comparison:consumer_svm
benchmarks/http/run.sh --prepare "$BEMO_REPO"
python3 tools/bench/fixed_work.py --cpu 12 --revision "$(git rev-parse HEAD)" \
  --perf /opt/elide-perf/perf --output build/check --smoke
python3 tools/bench/fixed_work.py --cpu 12 --revision "$(git rev-parse HEAD)" \
  --perf /opt/elide-perf/perf --output build/baseline
```

Use the actual build revision and identify any uncommitted overlay. Use
`--suite json`, `--suite protobuf`, `--suite http` or repeat `--case` for a
subset. On Linux and macOS, `--suite protobuf --protobuf-confirmation` selects the same readers as the
[ARM64 confirmation](../benchmarks/results/arm64-protobuf-close-20261229/steady/manifest.json).
It uses the static plan for opening and ordinary decode, the owning slab
for large decode and the generated host reader for consumption. It keeps
every rival. Omit the flag to measure the full set of readers.
Every invocation needs a new output directory. Smoke runs verify
fixture checksums and counter collection with little work and produce no scores.
The default capture runs eight fresh processes per engine, rotating the start
position and reversing each successive pair. Every engine in a group does the
same number of measured rows or replays. Setup, tier checks and warmup precede
the measured loop. GC within that loop counts.

* **Wall time** is elapsed nanoseconds per document, message or HTTP replay.
* **Instructions** are retired user-mode instructions per item. The counter
  starts disabled. The driver waits for acknowledgements around the loop, so
  the count includes a small fixed cost for clocks and control. These hardware
  counts are separate from CodSpeed simulation.
* **RSS** is the high-water mark in KiB for the entire child process, including
  runtime startup, shared fixture setup, warmup, compilation and native memory.
  Engines share an image per suite. Protobuf opens Buffa even for stock, and
  JSON competitors can initialize other libraries. RSS cannot isolate a single
  library's footprint. Keep the same work sizes and heap settings across runs.

Only use directories with `complete.json`. The manifest and `samples.jsonl`
preserve order, work counts, raw counters and commands. `summary.json` reports
each candidate against every rival. `scoreboard.tsv` picks the largest median
paired TruffleData/rival ratio independently for each metric, with the observed
range. Below 1 favors TruffleData. In `winners.tsv`, `all_pairs` requires the
**same candidate** below 1 on all three metrics against every rival in every
fork. `paired_medians` applies that rule to the within-pair ratio medians.
A dash means no candidate qualified. Treat overlapping results as unresolved and repeat
close calls on a quiet host. Confirm any optimization with paired before/after
SVM runs and the existing correctness, allocation and graph checks.

### Repeating the Linux protobuf RSS comparison

The same Linux executable can have a different resident footprint after
being copied to a new file. To test repeatability, stage both images from
[the profiling build](#profiling-a-close-comparison) in `images/` and run
the [RSS companion](../tools/bench/protobuf_rss.py) on a quiet Linux CPU.

```sh
python3 tools/bench/protobuf_rss.py --images images --revision "$(cat REVISION)" \
  --cpu 12 --perf /opt/elide-perf/perf --output build/protobuf-rss
```

Supply the exact image revision in `REVISION` and put GraalVM's `jfr` on
PATH. The command uses two private copies on executable tmpfs by default
(`--tmpfs /dev/shm`, `--replicas 2`). Each copy needs space for both
images. All readers and controls in each run use the same score file,
work counts, heap settings and checks as `--protobuf-confirmation`.
Scoring finishes before the RSS snapshots, perf and JFR replays start.
The tool verifies the hashes and removes its temporary copies on exit.

`rss.tsv` reports the per-reader range across forks. The lead in each
fork is the lowest peak RSS of any control minus the reader's peak RSS
in KiB. A positive minimum means the reader won every fork. Keep all
replicas and record the filesystem with the results. The process high-water
mark includes resident tmpfs mappings. It excludes the cost of staging
the full images elsewhere in host memory. Compare disk-backed deployments
separately using the ordinary fixed-work command. See the
[Linux RSS results](../benchmarks/results/linux-amd64-protobuf-20261229/rss/)
for the measured effect of staging on this host.

### Comparison boundaries

* JSON uses x86-64-v3 for all engines so simdjson-java participates. Scalar,
  mixed, numeric endpoints, all coordinates and NDJSON are separate workloads.
  Mixed ingestion includes ten reads. Compare generic owned interop with
  tree parsers, and borrowed access with Jackson streaming and simdjson-java.
  A typed projection assumes a schema. Peak reads reuse parsed documents.
* Protobuf compares protobuf-java with generated records, owning slabs and
  borrowed sessions. Decode checks values before timing decode and release.
  Resident includes consumption. Slabs and sessions use prepared native input
  there, while stock uses heap bytes. The heap groups start with byte arrays
  for all participants. Interpret and peak reuse messages and include a
  separate stock host-interop control. The schema-specific `generated-getters`
  runs typed reads inside the guest. `generated-host` calls the same typed
  reads behind one host boundary per row, matching the direct protobuf-java
  control. Both use the same owned records and build-time plan as
  `generated-static`, which continues to measure shared guest access.
* HTTP covers valid HTTP/1 request and response heads with intact and fragmented
  prefixes and one HTTP/2 DATA prefix. The Rust driver verifies parsed values
  before measurement. The timed static call includes the complete replay.
  Sockets, body transfer, HPACK and Java snapshots are outside the interval.

### Checking plan costs

Use `--case json-generic-plan-open --case full-plan-open` for the cost of
opening a plan and consuming one input. Both run in a warm context with the
same reader and the first fixture row. Each iteration binds the plan, decodes,
reads and releases any owned resource. The protobuf runtime control constructs
the same language-independent model as the image holder. The generated
accessor still verifies the schema in both arms.

For reuse, run `--case json-generic-ingest --case full-resident`. JSON
`simdjson-generic-projected-runtime` and `simdjson-generic-projected` use
the same typed projection. Compare `simdjson-generic-runtime-plan` and
`simdjson-generic-static` for the guest wrapper. The protobuf generated
arms share their decoder and access nodes. Its ordinary runtime fixture
builds a language-aware plan. That setup can affect process memory.

The mixed JSON projection has two static readers. Both bind the same
schema paths and metadata before the first decode. `simdjson-generic-projected`
specializes the reads in the last guest compilation tier.
`simdjson-generic-projected-host` keeps one host call per document, matching
the Jackson and DSL-JSON tree readers. Both run the same compiled outer
loop for `peak` and visit the same fields. Compare all three metrics from
one reader at a time. In particular, the host reader's process peak and
the specialized reader's time describe different configurations.

The two planned JSON wrapper engines and both plan-open paths use one
limit-1 conversion library per expression. Append `-shared` to a planned
wrapper name to reproduce the earlier reader, or `-split3` to test a larger
cache. The `-split1` names remain aliases. Untyped interop keeps its original
shared conversion library. The paired JSON runner reports planned wrapper
cells as unpaired across reader versions. This change affects the benchmark
consumer, so compare parsers with the same reader on both sides.

### Profiling a close comparison

Build the score images first and save them outside Bazel's output tree.
Build the diagnostic images separately with the same ISA and optimization
level. The C++ and Rust flags below keep native frames and line tables.
Run the HTTP build on the measuring host after preparing its corpus.

```sh
bazelisk build --strip=never --copt=-gline-tables-only --copt=-fno-omit-frame-pointer \
  --@rules_rust//rust/settings:extra_rustc_flags=-Cdebuginfo=1,-Cforce-frame-pointers=yes \
  //benchmarks/comparison:json_fixed_profile //benchmarks/comparison:consumer_fixed_profile
benchmarks/http/profile.sh
```

Copy `json-fixed-profile` and `consumer-fixed-profile` into the images
directory alongside the original score executables. Use the same source
revision and host. Put GraalVM's `jfr` on PATH or pass its absolute path.
Each `--cell` lists a scored group and the engines to inspect together.
Use `--all-cells` in place of the `--cell` selections to profile every
reader and control in the score manifest. It calibrates each profile
independently, so a slower control can collect useful samples without
running as many iterations as a faster reader. Both modes keep the
original score counts for RSS snapshots and hardware counter replays.
Use a fresh directory per invocation.

```sh
python3 tools/bench/fixed_profile.py --images images --scores build/baseline \
  --perf /opt/elide-perf/perf --output build/profiles \
  --cell response-106=batch,httparse --cell full-resident=slab-session,stock
python3 tools/bench/fixed_profile.py --images images --scores build/baseline \
  --rss-only --output build/memory --cell full-resident=slab-session,stock
```

The first pass records user cycles at 997 Hz with frame pointers and
injects Truffle JIT symbols from jitdump. It requests user call chains.
For samples that land in the kernel, `flat.txt` retains the kernel count
reported as `kernel_samples`. The application stack can show the
interrupted user frame for those samples. The driver increases work equally
within an explicit selection to collect useful samples. If injected JIT
code exists but a required guest frame is missing, it archives that
recording under `missing-guest/` and retries the affected recording
once with eight times the iterations. The guest frame check still applies.
Inspect `flat.txt`, `calls.txt`,
`stacks.txt.gz` and the original perf data in place. `process.jfr` and the
Native Image memory report in `record.log` include startup. Native memory
tracking does not cover every external allocator. Two additional passes
at the original iteration count measure branches and cache events without
multiplexing. All diagnostic image timings and counts stay out of scores.

The separate `--rss-only` pass uses the original score binary and verifies
its digest. It pauses at both measurement boundaries to read Linux
`/proc/PID/status` high-water, anonymous, file-backed and shared RSS in KiB.
These are diagnostic snapshots. The scored high-water mark includes shutdown.
See the [focused comparison and profile findings](../benchmarks/results/close-20261229/)
and the [Linux amd64 protobuf confirmation](../benchmarks/results/linux-amd64-protobuf-20261229/).

### Apple silicon companion

Build on an Apple silicon Mac with the pinned GraalVM CE and Rust toolchains.
Use a separate results series for each host and ISA. The [Darwin
driver](../tools/bench/darwin_work.py) uses the same fixed work, checksums,
rotation and paired statistics as Linux. It works with Python 3.9 and Command
Line Tools. Reserve the measuring machine, drain any workers and keep it free
of builds and other measurements. Restore its previous worker state afterwards.

```sh
mkdir -p images
bazelisk build --config=local //benchmarks/comparison:json_macos //benchmarks/comparison:consumer_macos
cp bazel-bin/benchmarks/comparison/{json-comparison-macos,truffledata-consumer-macos} images/
bazelisk build --config=local --strip=never --copt=-gline-tables-only --copt=-fno-omit-frame-pointer \
  --@rules_rust//rust/settings:extra_rustc_flags=-Cdebuginfo=1,-Cforce-frame-pointers=yes \
  //benchmarks/comparison:json_macos_profile //benchmarks/comparison:consumer_macos_profile
cp bazel-bin/benchmarks/comparison/{json,consumer}-macos-profile images/
```

For HTTP, first [extract the reference parsers](../benchmarks/http/README.md).
Set `JAVA_HOME` to the pinned CE distribution. The following commands stage
the three capacities without editing the production parser.

```sh
python3 benchmarks/http/stage_capacity.py build/inline
for n in 2 4 8; do
  dir=build/inline/$n/benchmarks/http
  "$dir/run.sh" --prepare --extracted && "$dir/profile.sh" || exit 1
  cp "$dir/static-only" "images/http-$n"
  cp "$dir/target/release/head-probe" "images/head-probe-$n"
  cp "$dir/target/profile/http-fixed-profile" "images/http-$n-profile"
done
```

If measuring elsewhere, copy `images/`, `tools/bench/fixed_work.py`,
`tools/bench/darwin_*.py`, `tools/bench/darwin_counters.c` and
`tools/bench/test_darwin_counters.py` with paths intact. Create
`benchmarks/http/` for corpus generation. Identify the actual source
revision and any benchmark overlay in `REVISION`. Use a fresh output path
per command. The smoke mode runs one short pass without a scoreboard.

```sh
cc -std=c11 -O2 -Wall -Wextra -Werror tools/bench/darwin_counters.c -o images/darwin_counters
python3 tools/bench/test_darwin_counters.py
run_apple_bench() {
  python3 tools/bench/darwin_work.py --images images --revision "$(cat REVISION)" "$@"
}
run_apple_bench --smoke --sweep --suite http --output runs/http-smoke
run_apple_bench --sweep --case response-106 --forks 16 --scale 4 --output runs/http
run_apple_bench --sweep --suite http --output runs/controls
run_apple_bench --sweep --case get-60 --case get-32 --forks 16 --scale 3 --output runs/short
run_apple_bench --split --case json-generic-peak --case json-generic-ingest \
  --case json-generic-plan-open --output runs/dispatch
run_apple_bench --suite protobuf --forks 8 --output runs/protobuf-all
run_apple_bench --case full-peak --case full-heap --case full-resident --case full-plan-open \
  --case text-ascii-256-resident --case text-ascii-4096-resident --output runs/protobuf
python3 tools/bench/darwin_profile.py --images images --scores runs/dispatch --output profiles/dispatch \
  --cell json-generic-peak=simdjson-generic-static,simdjson-generic-static-shared
python3 tools/bench/darwin_memory.py --images images --scores runs/protobuf --output profiles/memory.json \
  --tiers --cell full-peak=generated-static,stock
```

* HTTP uses the four-slot image by default. `--sweep` runs `batch-4` and
  `batch-8` against `batch-2` and `httparse-4`. On the intact response,
  each image supplies its own httparse control.
* `--split` compares the original JSON reader with a conversion library
  per expression at limits 1 and 3. The manifest records unavailable
  simdjson-java vector support. `--scale` multiplies work equally per group.
* To compare generated protobuf code across revisions, save the baseline
  images as `images/truffledata-consumer-macos-before` and
  `images/consumer-macos-profile-before` before rebuilding. Run
  `run_apple_bench --pair-generated --case full-plan-open --case full-resident --case full-peak --forks 12 --output runs/binding`.
  The `-before` suffix selects the baseline image in scores and diagnostic
  replays. Compare each engine to its own baseline in `summary.json`.
  The scoreboard picks the strongest rival in each metric.
* For a same-engine pair, suffix the older score and profile image names
  with `-before`. For HTTP, include `head-probe-4-before` so both builds
  validate the corpus. Repeat `--pair-engine` to select multiple candidates
  common to every requested case. For example, run
  `run_apple_bench --pair-engine batch --case response-106 --output runs/response`.
  The ordinary external rivals run on the current image. Use identical
  fixtures and toolchains across revisions, including the same
  `--planned-reader-version` for the planned JSON wrappers.
* The [helper](../tools/bench/darwin_counters.c) reads task-wide
  `proc_pid_rusage` instructions and cycles at the two FIFO gates.
  They include system work and a small handshake cost. Linux counts
  user-mode instructions only. Keep these series separate. Darwin
  `wait4` returns lifetime peak RSS in bytes, converted to KiB. The two
  RSS and physical footprint snapshots describe the boundaries. No core
  is pinned. Raw performance-core counters are preserved. Inspect
  `cycles / elapsed_ns` in process order. A sustained step can indicate
  a change in scheduling or power state. Keep that capture separate and
  repeat the whole comparison on a quiet host. A temporary
  `caffeinate -disu` assertion can keep the Mac awake for the run.
* The [profiler](../tools/bench/darwin_profile.py) records one second of
  main-thread stacks inside a longer loop on a separate symbol-bearing
  image. It keeps JFR, native memory reports and the full sample tree.
  If a validated replay finishes in under one second and the sampler
  catches the final wait, the profiler saves the rejected files under
  `short-replay/` and retries once with more iterations. A second
  overlap fails the capture. This leaves all score records untouched.
  Compilation logs resolve anonymous code addresses to Truffle roots
  within the same process. Individual inlined guest methods and Java
  source lines may be unavailable. Check `unknown_leaves` and use
  `jfr summary` on the build Mac. The [memory replay](../tools/bench/darwin_memory.py)
  checks the score binary digests and compares default and 16 MiB young
  generations. The optional tier controls use that fixed young generation
  with compilation tracing. Diagnostic runs never enter the scoreboards.

See the [first arm64 measurements](../benchmarks/results/arm64-20261229/),
the [paired adoption results](../benchmarks/results/arm64-adoption-20261229/),
the [follow-up on JSON strings, protobuf decoding and HTTP headers](../benchmarks/results/arm64-followup-20261229/),
the [protobuf matrix with matched plan setup](../benchmarks/results/arm64-protobuf-20261229/)
and the [varied Unicode comparison and full protobuf rerun](../benchmarks/results/arm64-protobuf-close-20261229/).

## Build-time plan matrix

JSON, Protobuf, rkyv, Bebop, YAML, CSV and Cap’n Proto use generated static plan holders. Each fixed-work CPU region runs 8 × 256 operations. Decode-and-read consumes single-ID documents with IDs 0 through 255 and closes scoped results. Retained-read alternates between two live results containing 0 and 255. Both sums must equal 32,640. Schema generation, runtime binding, fixture creation and warmup take place outside the CPU region.

The wall suite uses the same workload on Native Image. It measures each format with guest compilation disabled and enabled. The read root records execution in compiled code, and the harness checks the requested state after warmup. Each round includes call-target entry, the numeric result returned to the host and checksum validation. The calibrated thread allocation counter reports Java heap bytes per operation. For these small records, call overhead and boxing can account for a substantial part of a retained read.

CodSpeed simulation records in-region instruction counts. The walltime integration reports nanoseconds per row and retains the underlying elapsed time, operation count and Java heap deltas. The pinned CodSpeed runner uses its official exec harness for process memory. Its process-level allocator measurements include Native Image startup, fixture and binding setup, warmup, the selected stage and shutdown. SVM manages Java objects inside heap regions, so process allocator events and Java heap bytes answer different questions.

Wall-time series include the platform and a fingerprint of the runner name,
CPU model and logical CPU count. Hardware changes start a new series.
`plan-rounds.csv` retains all 35 rounds per case. The job summary and
`hardware.json` show the range and median of the five process medians.
Relative median absolute deviation above 2% or a slowest-to-fastest increase
above 10% flags a case for review. All rounds still reach CodSpeed.

Capture wall time and allocation locally with the following commands.

```sh
bazelisk build --config=local //benchmarks:plans_native
python3 tools/bench/plan_metrics.py capture --output plan-rounds.csv
```

The default capture alternates AOT and JIT order over five forks per mode. Each fork discards 16 batches per stage and reports seven rounds. Keep the original counters with a README update so the medians can be checked independently.

For a local CPU simulation, build `//benchmarks:simulation` for Linux amd64 and replay the same named regions under Callgrind. The repository's [Valgrind container recipe](../benchmarks/results/csv-writers-afa4aa5/README.md) builds the default `td-valgrind-trixie` image.

```sh
python3 tools/bench/replay_plans.py --binary bazel-bin/benchmarks/truffledata-simulation --output plan-profiles
```

The replay saves one compressed profile per case and a JSON report with the binary digest, container identity, instruction totals and instructions per row.


## Timed RPC and JSON comparisons

The [0.27.0 report](../benchmarks/results/perf-0.27.0/README.md) includes the
raw samples, controls, ownership differences and rejected experiments.

The [comparison workflow](../.github/workflows/comparison.yml) runs the payload
matrix on `linux-amd64-hwbench` every Monday at 08:23 UTC and on manual
dispatch. It keeps raw measurements for 30 days. The Linux driver uses CPU
affinity and GNU time. Manual comparisons also force the Bazel test to
execute locally with the test cache disabled. Run `tools/bench/payloads.sh`
after building the four images below to capture a single revision locally.
Each run needs a fresh output directory. To change the default, pass the
directory of built executables first and the new output directory second.

On a Linux x86-64 host with GNU time, build both revisions with the same harness,
pinned toolchain and portable Native Image flags. Save the executables separately.
These commands use the current executable as the candidate. Choose an allowed CPU.

```sh
bazel build //benchmarks/comparison:{rpc_svm,consumer_svm,json_svm,json_io_svm}
images=bazel-bin/benchmarks/comparison
taskset -c 12 python3 tools/bench/rpc_pair.py \
  before/rpc-comparison "$images/rpc-comparison" results/rpc.json
taskset -c 12 python3 tools/bench/consumer.py --runtime svm --pin \
  --binary baseline=before/truffledata-consumer --binary candidate="$images/truffledata-consumer" \
  --engines baseline=stock,slab-session --engines candidate=stock,slab-session \
  --groups text-utf8-4096:decode,text-utf8-4096:resident \
  --source "$(git rev-parse HEAD)" --output results/text
taskset -c 12 python3 benchmarks/comparison/json_io_pair.py "$images/json-io-comparison"
taskset -c 12 python3 benchmarks/comparison/json_io_pair.py --latency "$images/json-io-comparison"
bazel test --config=remote_arm64 //benchmarks/comparison:arm64_payload_smoke
```

RPC samples are payload-only. Each fresh process creates a context, then measures
fixture construction plus the first request separately. Steady-state ns/op and
Java heap bytes/op are batch medians. Individual p50, p95 and p99 samples include
the clock and pauses. RSS is the peak for the entire process, including GraalJS
and context startup. The JS case invokes a real JavaScript handler with host
access disabled, checks and snapshots its reply and writes to a direct buffer.
No network, HTTP/2, gRPC framing, compression or scheduling is timed here.

The optional protobuf modes are `text-{ascii,utf8}-{16,256,4096}`. Decode
leaves the text untouched. Resident includes the read. The paired JSON driver
(`//benchmarks/comparison:json_typed_pair`) runs complete groups on pinned
CPUs. Group 5 includes typed guest and projection access, group 6 includes
validation, prepared paths and borrowed access, and group 8 compares both
sparse and full numeric reads. A missing historical engine is marked
candidate-only. Compare like output types and work before computing a ratio.

The JSON I/O driver measures strict validation, Latin-1 and UTF-16 guest input,
UTF-8 input, escaped and multilingual strings, exact decimal conversion, chunked
NDJSON and compact writes. The `guest-reserved` control first validates a larger
document outside the timer so that the session can use simdutf's single-pass
conversion. Compare it with `guest` at the same size and encoding in the same
image. Its latency run times each document separately except
for NDJSON, where one observation covers the entire 32-document stream. A
second executable with `--inputs` compares common input cases across revisions
that differ in writer support. The ARM64 smoke target checks representative
checksums and records samples on a single worker. Use paired repeated runs
before treating those samples as performance evidence.
