# Native Image payload comparisons for 0.27.0

On the full protobuf fixture, the reusable session took **280 ns** to decode and release a
message. The 0.26.0 session took 645 ns and protobuf-java took 624 ns. For the ten reads on the
mixed JSON fixture, a typed projection took **491 ns** including decode, while the generic
owned interop path took 783 ns. fastjson2's tree took 642 ns. A caller that needs a durable
tree or a mutable generated message should compare those outputs separately.

These are single-host measurements on Linux x86-64, AMD Threadripper PRO 9965WX, CPU 12.
The baseline is v0.26.0 (`f7283911`) with the new harness where necessary. The main paired
candidate is `cefe4ecf`. Text and unknown-field comparisons use the earlier
`2b5828a9` build with their respective changes. The samples below cover different work and cannot be added together.
The portable images used the repository's pinned GraalVM, serial GC, compatibility ISA,
no PGO and prebuilt native distribution rules. See [the commands](../../../docs/BENCHMARKS.md#timed-rpc-and-json-comparisons).
Raw results include binary digests, timing windows and fork identity. The host was shared.
Ranges describe the observed spread across processes.

## Protobuf

Time in ns/message, lower is better. Three fresh processes per cell. A seven-fork
repeat on the earlier build also measured 280 ns for full session decode.
Resident includes decode, field use and release. The large input is a separate workload.

| Work | protobuf-java | 0.26 session | Candidate session | Owning native slab | Generated owned |
| --- | ---: | ---: | ---: | ---: | ---: |
| Full decode | 624 | 645 | 280 | 314 | 700 |
| Full resident | 665 | 885 | 492 | 541 | 725 |
| Holdout resident | 2,046 | 2,079 | 1,050 | 1,236 | 2,268 |
| Large decode | 187,221 | 166,694 | 49,488 | 75,799 | 203,683 |

Session results are borrowed. An owning slab can outlive the session. Session decode reported
40 Java bytes per row, plus reusable native arena capacity of 856 bytes per input on the full
fixture. The generated read loop at peak was 20.9 ns versus 35.8 ns for the stock boundary and
47.1 ns for the slab. In the interpreter the stock boundary won at 36.3 ns versus about 174 ns
for generated-owned. The stock host-interop control was 1,532 ns in the interpreter. The
compiled guest, host boundary and full payload cells have different cost models.

### RPC buffers

Five fresh processes per cell. Times are medians of batch medians. Tail columns show
the median across processes of individual timed calls, including clock cost and pauses.
The payload is a two-byte Int32Value. The unknown case adds a 64 KiB field. The writer
uses an already decoded nested Type and a reusable direct destination. JS includes a
real GraalJS handler, checked reply snapshot, sizing and writing. Transport and scheduling
are outside these times.

| Work | 0.26 ns | Candidate ns | Stock ns | Candidate Java B | p50 / p95 / p99 ns |
| --- | ---: | ---: | ---: | ---: | --- |
| Heap input | 13.5 | 14.3 | 36.6 | 32 | 30 / 30 / 60 |
| Direct input | 84.6 | 16.0 | 60.8 | 32 | 30 / 31 / 60 |
| Heap plus unknown | 16,621 | 1,955 | 18,886 | 65,800 | 1,742 / 11,908 / 13,640 |
| Direct plus unknown | 769,024 | 2,134 | 21,048 | 65,816 | 1,843 / 11,548 / 13,981 |
| Size and write | 873 | 203 | 206 | 24 | 210 / 220 / 240 |
| JS request to reply | 1,264 | 1,168 | — | 936 | 561 / 581 / 631 |

The writer reached approximate parity with the stock writer, which allocated 192
Java bytes. A first cache layout enlarged every
small request from 32 to 40 bytes. The revised layout keeps compact rows at 32. The
heap-only scalar path still took slightly longer than in 0.26.0.

### Unknown fields

The [#38](https://github.com/elide-dev/truffledata/issues/38) control uses four
google.protobuf.Type messages with known fields, with either one large unknown field
or two 32 KiB spans interleaved with known fields. It checks the exact re-encoding
after overwriting the input. Numbers here are Java bytes allocated per message on SVM.
Both the JVM and SVM controls use seven windows per process and three forks.

| Input | Stock | 0.26 row | Candidate row | 0.26 Java slab | Candidate Java slab |
| --- | ---: | ---: | ---: | ---: | ---: |
| Ordinary | 344 | 840 | 840 | 336 | 336 |
| One extra field | 66,344 | 132,040 | 66,432 | 460,440 | 132,256 |
| Two interleaved spans | 66,640 | 164,840 | 99,224 | 493,232 | 132,232 |

Ordinary row decode was 355 ns versus 337 ns previously and 84 ns for stock. On the
interleaved input the Java slab took 4.2 µs versus 81.2 µs previously. Extra temporary
allocation remains for fragmented unknown fields. The Java slab can stage a suffix after
32 disjoint ranges or a rejected packed enum. This fixture measures the public Java
decoder separately from the Buffa native producer.

On the JVM, interleaved input took 6.45 µs for rows and 3.91 µs for Java slabs,
down from 18.07 and 36.68 µs. Stock led at 2.25 µs and allocated 66,776 bytes
versus 99,416 for rows and 132,264 for Java slabs.

### Payload text

Session resident time includes materializing the selected string. Decode-only time
does not. Input labels specify the number of payload bytes.

| Text | Stock resident ns | 0.26 session resident ns | Candidate session resident ns | Candidate session decode ns |
| --- | ---: | ---: | ---: | ---: |
| ASCII 16 | 210 | 357 | 236 | 146 |
| ASCII 256 | 301 | 484 | 320 | 164 |
| ASCII 4096 | 1,432 | 1,922 | 1,474 | 317 |
| UTF-8 16 | 232 | 393 | 265 | 156 |
| UTF-8 256 | 573 | 707 | 407 | 172 |
| UTF-8 4096 | 4,801 | 5,101 | 2,424 | 306 |

Stock still leads on short text. The session caches a bounded byte array, uses
the producer's validated ASCII bit and sends larger non-ASCII strings through
the same Native Image bulk conversion as the owning view.

## JSON

The following cells use the same ten reads and checksum across 32 mixed documents.
The typed controls know the schema. Prepared paths verify the keys on every lookup.
Borrowed values expire at callback exit. A caller that needs to retain an object must
account for this ownership difference.

| Mixed document | Ingest and read ns | Retained compiled read ns |
| --- | ---: | ---: |
| Typed primitive projection | 491 | 7.6 |
| Prepared paths on a borrow | 574 | — |
| Generic borrowed interop | 613 | — |
| fastjson2 tree | 642 | 96.4 |
| Prepared paths on owned input | 684 | — |
| DSL-JSON map | 734 | 97.2 |
| Generic owned interop | 783 | 27.2 |
| Typed lazy guest | 805 | 169.0 |
| Typed static plan | 915 | 231.2 |
| Typed runtime plan | 921 | 227.4 |
| jsoniter Any | 1,017 | 124.4 |
| Jackson tree | 1,228 | 73.1 |
| Gson tree | 2,174 | 252.3 |

Strict validation alone took 270 ns on this corpus. Generic decode and close without a read
took 483 ns. The conventional generic owned read regressed from 768 to 783 ns on shard 5,
with a similar small slowdown on the other two control shards. The mixed typed structural
fixture improved from 1,212 to 1,114 ns. On the earlier candidate, shape churn fell from 1,459 to 1,289 ns. Flat typed
ingestion was effectively unchanged at 155 ns compared with 152 ns.

On numeric JSON the sparse interop path took 7.51 µs per document versus 7.50 µs on
0.26.0. Reading every coordinate as binary64 took 18.86 µs, compared with 50.70 µs for
fastjson2 configured for doubles and 80.57 µs for Jackson. The sparse fastjson2 default
(16.64 µs) performs different work. Exact decimal results have a separate scale-sensitive
control. CPU simulation counts, standalone native probes and timings are kept separate.

### Materialization and streaming

The single-revision run of the weekly script measured the following on the
selected code. Java heap excludes native storage. Streams amortize setup over
the full series of documents. A snapshot can be kept after closing the session.

| Mixed document | ns/doc | Java B/doc |
| --- | ---: | ---: |
| Streamed interop | 602 | 305 |
| fastjson2 tree | 646 | 1,372 |
| Jackson streaming | 720 | 808 |
| Owned interop | 783 | 384 |
| Streamed Java export | 1,212 | 1,219 |
| Jackson tree | 1,223 | 2,245 |
| Snapshot | 1,262 | 1,184 |
| Java export in a session | 1,362 | 1,240 |
| Java export from an owned message | 1,485 | 2,448 |
| Truffle export in a session | 1,513 | 1,653 |
| Gson stream of lines | 2,276 | 13,636 |

Full Java and Truffle export remain costly. The portable image did not provide
the vector width required by the separate simdjson-java comparator. All the
TruffleData JSON engines above use the linked C++ implementation.

### Exact numbers, output and streaming

The decimal array contains 16 values per document.
A final equality check covers both unscaled values and scales. The scanner only removes insignificant
whitespace from previously validated input. Its validation-inclusive control uses the
same session validator. Every writer preserves the original escapes and numeric spelling.

| Work | Control ns/doc | Selected ns/doc | Selected Java B/doc |
| --- | ---: | ---: | ---: |
| BigDecimal from tape token text | 3,319 | 3,401 | 3,900 |
| Direct BigDecimal array | — | 1,227 | 848 |
| Jackson BigDecimal | 1,654 | 1,676 | 1,618 |
| NDJSON, single feed | 487 | 501 | 41 |
| NDJSON, 1,460-byte feeds | 515 | 523 | 44 |
| NDJSON, 61-byte feeds | 7,069 | 852 | 126 |
| Mixed compact write | 567 | 303 | 0 |
| Mixed decode and compact | 1,142 | 848 | 88 |
| Numeric compact write | 7,140 | 3,048 | 0 |
| Numeric decode and compact | 13,611 | 9,418 | 88 |

The first six rows use the selected build against 0.26.0. The four output rows
compare the byte loop in `2b5828a9` with the selected word loop, using the earlier I/O driver for both. A retained document is required
for write-only. A simple scanner on validated bytes still led on short mixed input
at 226 ns. Numeric round trip was slower in the earlier lab pair (13.68 to 14.34 µs).
The selected pair and weekly repeat both measured 9.42 µs. The p99 on
61-byte chunks was 30.7 µs **per 32-document stream**. The improvement came
from handling an incomplete batch without throwing a C++ exception. Input that
is still incomplete at end of stream must fail.

### SIMD choices

simdjson supplies the structural index and UTF-8 validation. The checked second
stage writes the tape or typed slots and handles duplicates, limits and exact
tokens. For repeated scalars the type plan starts from the known index and counts
delimiters before the full walk. The validation-only path avoids building a
document or reserving key space proportional to a large scalar array. Escaped
keys use offsets into the growing pool.

simdutf handles guest input conversion and bulk text output. The one-pass input
path requires room for the largest possible expansion plus simdjson padding.
Otherwise the session sizes the exact output first. The typed path reuses ASCII
metadata for length limits. The compact writer checks machine words for quotes,
escapes and whitespace and falls back at boundaries. It does not call a vector
minifier. No speedup is inferred from an instruction count or a particular ISA.

Median ns/document for guest strings including export to a TruffleString. Each
fixture alternates escaped and unescaped text. The last column uses a separate
process that validated a larger document once outside the timer. The buffer then
had room to fuse validation and conversion of UTF-16, or to skip a Latin-1 sizing pass.

| UTF-8 wire size | 0.26 guest | Selected guest | Selected with room |
| --- | ---: | ---: | ---: |
| Latin-1 16 | 194 | 201 | 198 |
| Latin-1 256 | 388 | 388 | 381 |
| Latin-1 4,096 | 2,881 | 2,941 | 2,829 |
| UTF-16 16 | 249 | 215 | 206 |
| UTF-16 256 | 561 | 516 | 505 |
| UTF-16 4,096 | 4,722 | 4,715 | 4,506 |

The extra capacity helps most on the large inputs. The implementation only
uses spare room already available in the session. It avoids preallocating
three times the input for every caller. On raw 4,096-byte inputs, validation
alone fell from 1,329 to 1,241 ns for the Latin-1 corpus and 1,101 to 1,034 ns
for the multilingual corpus.

### Decisions from the paired experiments

* Keep session text reuse. With the other session improvements held fixed, UTF-8
  resident time for 4,096 bytes fell from 5,050 to 2,680 ns and 256 bytes fell
  from 621 to 413 ns. Full resident fell from 556 to 496 ns.
* Omit the generated-codec experiment. It combined a different first-byte varint
  branch, charset selection and fixed-width sizing. Generated-owned on UTF-8
  256 rose from 749 to 943 ns. There was an improvement on long ASCII, with
  no consistent gain on the full input. These numbers do not isolate each edit.
* Omit the shared typed-plan scratch slot. Flat typed ingest rose from 257 to
  264 ns and specialized ingest rose from 262 to 277 ns. Some mixed cells
  improved, but this adds ownership and synchronization to every small plan.

A seven-fork repeat rotated three images. On 4,096-byte UTF-8 the generated-owned
path took 7,647 ns at 0.26.0, 8,138 ns with the shortcuts removed and 9,427 ns
with the shortcuts enabled. The holdout input took 2,334, 2,132 and 2,239 ns in
the same order. The earlier 2,770 ns result for the last case did not reproduce
at the same magnitude. We used the same-run comparison to decide.

### Rechecking the CI wall times

[CodSpeed](https://github.com/elide-dev/truffledata/pull/187/checks?check_run_id=154150316799)
reported two slower wall times and warned that hardware changed. We retrieved
`plan_measurement` from the [base](https://github.com/elide-dev/truffledata/actions/runs/49985206266)
and [candidate](https://github.com/elide-dev/truffledata/actions/runs/50004494325)
CI artifacts and checked both hashes against their build manifests. The test
merge `7f5265e2` has the same tree as `cefe4ecf`. On CPU 12 we alternated the
two binaries in each of six fresh process pairs per mode. Each process produces
seven rounds. These are median process medians in ns/row.

| Static plan | Mode | 0.26.0 | Selected code |
| --- | --- | ---: | ---: |
| JSON retained read | Compiled guest | 8.85 | 8.82 |
| Cap’n Proto decode and read | AOT | 59.11 | 57.46 |
| JSON decode and read | AOT | 148.57 | 153.11 |
| JSON decode and read | Compiled guest | 137.36 | 137.90 |
| Protobuf decode and read | AOT | 250.41 | 244.31 |
| Protobuf decode and read | Compiled guest | 236.97 | 234.26 |

Neither flagged wall-time slowdown reproduced on this host. The AOT JSON decode
and read cost about 3% more here. This fixture differs from the mixed projection.
The CPU simulation for RPC request decode estimated 23% of the previous cost
and response encoding 38%. Those ratios apply only to the simulation.

## How to read the raw samples

The [raw directory](raw/) contains gzip-compressed JSON. Each group below is
a separate run. Sources are available in [PR #187](https://github.com/elide-dev/truffledata/pull/187/commits).
Use `gzip -dc raw/selected-pairs/protobuf/results.json.gz | jq .summary` to
inspect the selected protobuf times and memory counters.

| Directory | Contents |
| --- | --- |
| `selected-pairs` | `cefe4ecf` versus 0.26.0 for protobuf, RPC, mixed JSON, numeric reads and input. Output in `io` uses the earlier byte loop as its baseline. The primary source for the first table and the mixed JSON scoreboard. |
| `weekly` | Single-build run of `tools/bench/payloads.sh` at `cefe4ecf` on the same host. Includes materialization, text, RPC and I/O. |
| `final` | Earlier `2b5828a9` versus 0.26.0 across all nine JSON groups, RPC, text and protobuf including the seven-fork recheck. The two unknown files compare the public row and Java slab decoders on JVM and SVM. |
| `pair` | Initial candidate `1f56c037`. Omits the failed mixed guest compilation group. The subsequent schema guard kept the existing graph limit. |
| `lab` | `2ed6b56b` with experimental small typed-plan scratch and the two protobuf changes under study removed. For JSON and I/O this variant is the candidate against `2b5828a9`, except inputs which compare against 0.26.0. For protobuf the variant is the baseline and `2b5828a9` the candidate. In `codecs`, `before` denotes 0.26.0. The separate `plans` folder contains the CI binary repeats. |
| `arm` | Linux AArch64 smoke samples from the first ARM qualification build before the generated codec rollback. A single worker ran checksums on decoded rows, JSON projections, numeric scans and RPC calls. Use these for correctness only. |
