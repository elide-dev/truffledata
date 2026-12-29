# Close Native Image comparisons, 2026-12-29

**Both JSON plan lifetimes beat all seven external engines on time,
instructions and peak RSS when reading the mixed input through a typed
projection.** The same plans lost on time and instructions when accessed
through the generic guest wrapper. This makes guest access the first
place to investigate for planned JSON. For a close three-metric race,
start with intact HTTP responses.

These are eight-fork paired measurements on one shared Linux amd64
Threadripper PRO 9965WX host, CPU 12, SMT sibling 36, performance governor.
Base revision `03a31b78` plus the benchmark changes identified in each
manifest. GraalVM CE 25.7.0-elide.16, no PGO. JSON uses x86-64-v3,
protobuf uses compatibility ISA and HTTP uses the static Native Image probe.
See [methodology and reproduction](../../../docs/BENCHMARKS.md#fixed-work-json-protobuf-and-http-comparisons).
No production code changed.

## Which part of planning wins?

The [plan comparison](plans/scoreboard.tsv) measures binding and reuse
separately. Values are process medians. Instructions are retired user
instructions per item. Peak RSS covers the entire process, including
startup, warmup, JIT and shared fixtures.

| Work | Path | ns/item | Instructions/item | Peak MiB |
|---|---|---:|---:|---:|
| Mixed JSON open and first read | Runtime | 3,902 | 64,666 | 79.0 |
| | Build-time | 1,807 | 35,133 | 40.3 |
| Protobuf open and first read | Runtime | 13,488 | 280,325 | 102.6 |
| | Build-time | 3,892 | 75,907 | 77.1 |
| Mixed JSON ingest and ten reads | Runtime projection | 496 | 10,717 | 48.1 |
| | Build-time projection | 494 | 10,717 | 47.7 |
| | Runtime guest wrapper | 1,035 | 20,348 | 80.4 |
| | Build-time guest wrapper | 1,037 | 20,348 | 80.4 |
| | Prepared tape members | 677 | 14,892 | 53.0 |
| | fastjson2 tree | 707 | 16,633 | 84.8 |
| | jsoniter Any | 1,031 | 27,478 | 83.5 |
| Protobuf full decode, read and release | Generated runtime | 721 | 18,730 | 144.6 |
| | Generated build-time | 718 | 18,687 | 143.9 |
| | Borrowed slab session | 490 | 12,514 | 151.1 |
| | protobuf-java | 647 | 14,063 | 101.3 |

Open repeats a fresh binding and a single checked record in a warm context.
Reuse starts with the plan bound and rotates 32 records. The open results
do not measure process launch. Both JSON projections use a known schema.
The wrapper and projection share the typed decoder. Both generated protobuf
paths share a decoder and guest nodes. The runtime open control creates the
same language-independent model as the image holder. The older reuse fixture
uses a language-aware runtime model. Stock protobuf starts from heap bytes,
the borrowed slab from a prepared native input. Neither the projection nor
the borrowed session provides an interchangeable durable tree.

* **JSON.** Among external rivals fastjson2 led on time and instructions,
  jsoniter on RSS. Prepared tape members also beat those leaders in every
  pair. On retained compiled reads, projection took 7.51 ns versus Jackson's
  72.93 ns, but used 74.8 MiB against about 69 MiB. Generic build-time
  guest reads took 202 ns. In that profile, `ConcurrentHashMap.get` and
  `LibraryFactory.getUncached` accounted for 18% and 17% of self cycles.
  Inspect repeated library lookups and guards before changing the parser.
* **Protobuf.** The build-time open profile spent 61% of inclusive cycles in
  generated `checkGraph`. Investigate reusing a validated accessor for the
  same immutable plan. Keep mismatch checks. Generated build-time retained
  reads took 21.8 ns versus 35.4 for stock, with 98.8 vs 53.9 MiB RSS.
  An independent full-resident replay already reached 142 vs 100 MiB
  high-water after warmup, then 144 vs 102 MiB after the loop. Separate
  compilation and setup costs before attributing the gap to message storage.

## Closest outstanding comparisons

The [first pass](close-1/scoreboard.tsv) selected historically close cases.
Each number below is the median within-fork TruffleData/rival ratio. Lower
is better. Brackets show the observed time ratio range. A range that
crosses 1 means the direction changed.

| Work and candidate | Wall time [range] | Instructions | RSS |
|---|---:|---:|---:|
| Intact 106-byte response, batch vs httparse | 1.010 [0.933, 1.053] | 1.058 | 0.992 |
| DATA prefix, frame vs strongest rival per metric | 1.001 [1.000, 1.001] | 1.070 | 1.000 |
| 256-byte ASCII, slab session vs stock | 1.036 [0.978, 1.105] | 1.121 | 1.468 |
| 4 KiB ASCII, slab session vs stock | 1.092 [1.084, 1.097] | 0.996 | 1.611 |
| Full resident, owning slab vs stock | 0.911 [0.899, 0.918] | 1.010 | 1.486 |

The HTTP response profile includes header storage growth and allocation.
Test whether those costs can be reduced without penalizing short requests.
The DATA paths took about 5.4 ns each. The frame used 76 instructions,
h2 used 71 and peek used 78. Nearly all cycle samples landed immediately
after the native return transition in `StaticProbe.run`. This cannot
attribute the difference to a particular parser instruction. The HTTP probe
excludes sockets, body transfer and HPACK. Both ASCII session profiles
showed string construction as the top sampled leaf.

## Evidence

The two runs are distinct builds. The second added matched projection
and open controls. Do not use the difference between builds as a speedup.
The first pass contains 312 scored launches and 19 selected profiles. The
second contains 400 launches and 27 selected profiles including additional
rival controls. The two directories each contain a manifest, compressed
raw JSON lines, a TSV scoreboard, a completion marker and compressed
diagnostic JSON. Each diagnostic includes artifact digests, top stack
leaves, hardware counter passes, Flight Recorder event counts and a
separate two-point RSS replay using the measured binary. Original perf
data, injected JIT objects, call trees, JFR and native-memory reports
remain on the measurement host. A Gson capture was repeated to separate
unnamed Linux vDSO clock stubs by caller. Those samples are labeled
`[vdso]`. Exact stub symbols remain unresolved. No diagnostic scores enter
the tables.

```sh
./bench --output runs/recheck --case response-106 --case data-9 \
  --case text-ascii-256-resident --case text-ascii-4096-resident \
  --case full-resident --case json-generic-ingest
./bench --output runs/plan-recheck --case json-scalar-ingest \
  --case json-generic-ingest --case json-generic-peak --case json-generic-plan-open \
  --case full-plan-open --case full-resident --case full-peak
```

These commands use the staged host launcher and current harness. For a
fresh checkout use the documented Python driver with the same case flags.
