# Apple silicon companion measurements · 29 December 2026

**The clearest three-metric win was planned JSON ingest with a typed projection.**
The closest HTTP change saved 291 instructions per intact response, but it
slowed a fragmented GET. Splitting the JSON reader's conversion caches made
compiled planned reads 4.1× faster. It also exposed a remaining string-copy
cost. Production code and defaults are unchanged.

These are paired Native Image runs on a single Apple M5 Ultra, 96 GiB,
macOS 27.3.1 arm64. The GitHub Actions runner and BuildBuddy executor were
idle and offline throughout the capture. Both were restored afterwards.
The binaries were built separately on a development Mac at `03a31b78`
with the overlay digest in each manifest. GraalVM CE 25.7.0-elide.16,
-O2, no PGO. JSON and protobuf used compatibility ISA and a 1 GiB heap cap.
All HTTP variants used apple-m1 and Rust beta-2026-11-28.

Times and counters below are process medians. Paired ratios are medians of
within-fork ratios. Brackets give the observed paired range. A range crossing
1 leaves the direction unresolved. Instructions include system work on
Darwin. Peak RSS covers process startup through shutdown. These values
belong to a separate series from the [Linux runs](../close-20261229/).
The Mac scheduler selected the cores. All scored processes reported at least
99% of gated instructions in the performance-core counter.

## HTTP

[16 paired forks](http/scoreboard.tsv) each replayed the four-header response
two million times per engine. Each benchmark image also ran its own httparse
control. The two-slot image is the unchanged parser. The staged variants
change both the parser and the returned head.

| 106-byte response | ns | Instructions | Peak MiB |
|---|---:|---:|---:|
| Two inline fields | 51.98 | 1,991 | 7.12 |
| Four inline fields | 44.40 | 1,700 | 7.08 |
| Eight inline fields | 45.52 | 1,707 | 7.08 |
| httparse in the four-slot image | 52.20 | 1,743 | 7.12 |

Against the matching httparse, four slots achieved 0.851× time
[0.795, 0.874], 0.975× instructions and 0.996× RSS [0.991, 1.002].
The memory difference is only a few pages. No reliable RSS victory.
The two-slot profile had 37 self samples in `_xzm_free_tc` and 27 in
`_xzm_malloc_tc` out of 758. Neither appeared in the four-slot main
thread's sampled stack. Both paths validate parsed values before timing.
Timing includes each parser's own head representation and destruction,
one native call per replay, and no sockets, body transfer or Java snapshot.

The [18 HTTP/1 controls and DATA prefix](controls/scoreboard.tsv) exposed a
short-request cost. In a [longer 16-pair confirmation](short/scoreboard.tsv),
four slots slowed the 32-byte-fragment GET by 3.0% [1.001, 1.061] and eight
by 10.0% [1.075, 1.138]. Keep the two-slot default. A response-specific
storage strategy merits a separate trial. DATA cost 81 instructions versus
77 for h2 and 87 for peek. Its time and RSS remain close.

## JSON

[Eight paired forks](dispatch/scoreboard.tsv) include the original shared
conversion library, one library per expression with cache limits 1 and 3,
and untyped interop controls. The same ten member reads and checksums run in
every mixed arm. The six available external ingest engines include four
tree or map readers, jsoniter Any and Jackson streaming. simdjson-java
reported unavailable vector support and is excluded.

| Mixed input | ns | Instructions | Peak MiB |
|---|---:|---:|---:|
| Build-time projection, ingest | 445.23 | 12,855 | 32.64 |
| Runtime projection, ingest | 447.99 | 12,855 | 32.71 |
| fastjson2 tree, ingest | 567.15 | 17,395 | 68.24 |
| Build-time wrapper, ingest | 811.65 | 23,902 | 64.91 |
| Per-site limit 1, ingest | 682.39 | 19,818 | 64.86 |
| Build-time wrapper, retained read | 178.38 | 6,531 | 130.75 |
| Per-site limit 1, retained read | 43.12 | 1,505 | 135.28 |
| Per-site limit 3, retained read | 43.09 | 1,505 | 135.27 |
| Untyped interop, retained read | 24.47 | 920 | 79.37 |
| Typed projection, retained read | 5.32 | 216 | 49.20 |
| Jackson tree, retained read | 51.61 | 1,812 | 42.19 |

Both projections beat every measured external ingest rival on all three
metrics. This is a schema-known read against general-purpose parsers.
Do not extrapolate to durable trees or unmeasured typed binders.

The split control shaved 76% off compiled planned read time and 77% off
instructions, while increasing peak RSS by 3.45%. Untyped interop was
essentially unchanged. This measures the fixture's effect. A real language
guest remains to be tested. With limit 1, 163 of 742 self samples landed
in String construction and 76 in `SvmTape_copyText`. Java allocation fell
from 381 to 237 bytes per row, versus about 1 for projection and untyped
interop. Investigate avoiding materialization for type-only reads while
preserving guest string behavior and lifetimes.

The [memory controls](dispatch/memory.json.gz) put both wrapper variants
near 90 MiB with a 16 MiB young generation. A traced single-tier diagnostic
reduced the split arm from about 92 to 78 MiB. This does not establish
a production flag change.

## Protobuf

[Eight paired forks](protobuf/scoreboard.tsv) include matched heap inputs,
prepared native inputs, retained reads and two ASCII lengths.

| Work | ns | Instructions | Peak MiB |
|---|---:|---:|---:|
| Full heap, owning slab | 499.83 | 14,024 | 145.68 |
| Full heap, generated build-time | 589.09 | 19,453 | 127.78 |
| Full heap, protobuf-java | 498.70 | 16,054 | 93.32 |
| Retained, generated build-time | 16.42 | 635 | 77.33 |
| Retained, protobuf-java | 29.29 | 1,170 | 32.80 |

The owning slab tied on time [0.994, 1.006] and used 12.6% fewer instructions,
with 56.7% more RSS. Borrowed sessions use prepared native input and a
different lifetime contract. Keep them separate from owning outputs.

Both retained paths compiled and measured about one allocated Java byte per
row. The 44.5 MiB peak gap was already visible at loop entry. The
[diagnostics](protobuf/memory.json.gz) show three generated compilations
and two invalidations, versus one stock compilation with a boundary around
host reads. A matched 16 MiB young generation barely changed that RSS gap.
With tracing and that young generation held constant, interpreted reads
reduced it to about 7 MiB but raised generated read time to about 245 ns.
Investigate compilation, invalidation and warmup before tuning record size.
This comparison changes the execution tier and warmup together and cannot
assign a byte cost to the compiler alone.

On 4 KiB ASCII, `GeneratedInput_utf16Length` took 675 of 777 self samples.
The generated decoder retired 86,515 instructions against stock's 8,063.
A word-at-a-time ASCII scan with strict UTF-8 fallback is the clearest
decoder experiment. Keep all mismatch, error, ownership and bounds checks.

## Planning

| Warm context, fresh binding and one read | ns | Instructions | Peak MiB |
|---|---:|---:|---:|
| JSON runtime | 3,129 | 83,365 | 63.97 |
| JSON build-time | 1,721 | 48,420 | 25.41 |
| Protobuf runtime | 11,855 | 307,861 | 95.61 |
| Protobuf build-time | 3,188 | 84,508 | 64.66 |

Build-time planning won all three metrics on both open workloads. Reuse
converged. The two projections retired the same instructions, and generated
protobuf resident decode took 585 ns build-time versus 587 ns runtime.
Open measures repeated binding in a warm context. The protobuf runtime
model in the reuse fixture differs from the open control.

## Evidence and reproduction

[Reproduction commands](../../../docs/BENCHMARKS.md#apple-silicon-companion)
cover the five captures above. They contain 1,328 scored process launches,
with smoke tests excluded. Each directory includes the manifest and image
hashes, compressed raw rows and full paired comparisons, a scoreboard and a
completion marker. In the sweep and split runs the scoreboard also considers
the original TruffleData controls as rivals. Use the full summaries for
individual comparisons. The [HTTP input source hashes](http-sources.json)
identify all three staged trees.

[Profile coverage](profile-coverage.tsv) covers 33 separate diagnostic
replays, 25,088 main-thread samples and 81 unresolved leaves. Each profile
has fewer than 3% unresolved leaves. The compressed profile reports include
top leaves, recording hashes and JFR event counts. The Mac uses native
symbols and same-process compilation addresses to resolve guest roots.
GraalVM reported unsupported Java source debug info on macOS. No claim
of inline source attribution is made. The full sample trees, recordings,
native-memory logs and score files remain in the private capture directory.
