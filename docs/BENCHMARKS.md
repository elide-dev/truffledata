# Continuous simulation benchmarks

Every main push and pull request runs the reusable
[CodSpeed workflow](../.github/workflows/benchmarks.yml). The suite has
66 stable identities in [cases.json](../benchmarks/cases.json). Executable
workloads live in [SimulationBenchmark.java](../benchmarks/src/main/java/dev/elide/truffledata/bench/SimulationBenchmark.java).
Bazel builds a Linux amd64 Native Image with the library's pinned GraalVM and LLVM
toolchains through BuildBuddy RBE/RBC. The CI client executes it under CodSpeed
simulation, using native region hooks and action pins shared with Komodo.
Authentication uses GitHub OIDC. The benchmark image declares the generated
Protobuf accessors and JDBC proxy interfaces it uses; these fixture-specific
reachability settings are not general metadata for arbitrary consumer schemas.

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

## Build-time plan matrix

JSON, Protobuf, rkyv, Bebop, YAML, CSV and Cap’n Proto use generated static plan holders. Each fixed-work CPU region runs 8 × 256 operations. Decode-and-read consumes single-ID documents with IDs 0 through 255 and closes scoped results. Retained-read alternates between two live results containing 0 and 255. Both sums must equal 32,640. Schema generation, runtime binding, fixture creation and warmup take place outside the CPU region.

The wall suite uses the same workload on Native Image. It measures each format with guest compilation disabled and enabled. The read root records execution in compiled code, and the harness checks the requested state after warmup. Each round includes call-target entry, the numeric result returned to the host and checksum validation. The calibrated thread allocation counter reports Java heap bytes per operation. For these small records, call overhead and boxing can account for a substantial part of a retained read.

CodSpeed simulation records in-region instruction counts. The walltime integration reports nanoseconds per row and retains the underlying elapsed time, operation count and Java heap deltas. The pinned CodSpeed runner uses its official exec harness for process memory. Its process-level allocator measurements include Native Image startup, fixture and binding setup, warmup, the selected stage and shutdown. SVM manages Java objects inside heap regions, so process allocator events and Java heap bytes answer different questions.

To capture wall time and allocation locally:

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
matrix weekly on Monday at 08:23 UTC and on manual dispatch. It keeps raw
measurements for 30 days. These shared-runner samples help identify changes
to investigate in pinned before-and-after runs. Run `tools/bench/payloads.sh`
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
