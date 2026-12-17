# Native JSON decoder

The C++ decoder runs its checked stage2 grammar over simdjson 5.1.1's stage1 structural index into the compact tape, without an intermediate DOM. Myna ABI v4 is available on demand for interchange. Typed plans write fixed scalar
slots instead. Both sit behind one versioned C ABI, `json.seam` (application ABI 10),
which generates the direct SVM `@CFunction` bindings and JVM FFM handles. The Java
owners, guest interop, export and snapshot contracts are described in
[docs/JSON.md](../../docs/JSON.md).

## Compact tape (ABI 10)

`decoder.h` drives the structural walk into the compact tape of `//tape/native:ctape.h` (plan
`docs/superpowers/plans/2026-11-07-tape-gbps.md` §3): one 64-bit word per value, a second
word for numbers, containers and escaped (pool-owned) text; number and string words carry
their exact token or body span in the retained input, keys carry the `KEY` flag and strings
the `ASCII` flag, so there are no lexical-span or key-meta side tables. When directories are requested, every object of at
least two members gets a directory run of `key_offset << 32 | FNV-1a` entries, and the
duplicate-key check happens while that run is sorted (equal hashes are byte-compared); one-member
objects have none. `stage2_walk<structural_null_writer>` is the validate-only walk
(`TD_JSON_VALIDATE_ONLY`): the same limits and the same sorted-run duplicate check over a
scratch key stack. The Java session uses this mode for `validate` on both runtimes.
Decodes that return a document, retains and streamed documents publish
an 88-byte `td_tape_view` descriptor (`json.seam` `TapeView`), with a text arena indexed by
word. `JsonResult` is 88 bytes; lexical and key metadata side tables have been removed.
`JsonLimitsStruct.flags` is reserved and must be zero. Session/stream decode flags separately include `TD_JSON_WANT_DIRECTORIES`; sink-only paths omit directories and retention reconstructs them transactionally. `td_json_result_myna` converts a
compact result into an independently owned Myna ABI v4 result with its own input copy.
The previous Myna and generic On-Demand producers live only in `testing/myna_oracle.h` and `testing/ondemand_decoder.h`, for differential tests. All successful typed decodes use stage2. On a failed nested or repeated decode, On-Demand replays the input for diagnostic parity.

## Generic documents

The decoder accepts every root kind, rejects decoded duplicate keys and trailing
input, and validates number grammar without restricting numeric range. Every value
is visited before a result is published.

Each document retains its input. `td_json_decode` copies it once into padded
storage. `td_json_decode_adopted` parses caller memory in place when `capacity`
leaves `SIMDJSON_PADDING` readable bytes past `length`; otherwise it copies once
and `copied_input_bytes` equals `length`. The library never frees adopted memory;
the caller keeps it valid until `td_json_release` returns.

Parsers are leased from a bounded process-wide pool (at most eight idle) and
returned before decode completes. Unescaped strings reference retained input; stage2 decodes escaped strings directly into
the message-owned pool. Even short strings use those regions, rather than inline node bytes. No retained document depends on parser scratch, so parser reuse cannot
overwrite a live document. A document cannot be copied or reparsed.

Numbers are classified once:

| Token | Node |
| --- | --- |
| Integer within `int64` | I64 |
| `-0` | F64 `-0.0` (simdjson folds it into integer zero) |
| Integer above `int64` within `uint64` | U64 |
| Other token with a finite `get_double()` | F64, simdjson's nearest binary64 |
| Anything else, such as `1E400` | DECIMAL, referencing the token in the input |

String and number words retain their exact lexical span in the input. Owned text carries
a second word `offset << 32 | length` for its original token, including quotes and escapes.
Containers, booleans and null have no lexical text. `SvmTape`, `SegmentTape` and `HeapTape`
read the same words directly, and skip second words during traversal.

Directories contain `(FNV-1a hash, key word offset)` entries sorted by unsigned hash,
then offset. Every object with at least two members has a directory; singleton objects
are scanned. Java lookup validates a remembered directory rank against the current key's
bytes. ASCII and key flags are embedded in the word, without a separate side table.

### The lean walk

- Common signed integers with up to 18 digits take a checked integer path.
  Other tokens go through simdjson's inline number parser. Tokens that
  cannot be classified as finite numbers must still pass the JSON grammar
  before becoming DECIMAL references. Both paths preserve negative zero.
- Stage 1 validates UTF-8 and rejects unescaped control bytes. Stage 2 scans
  for quotes and backslashes, records the ASCII flag and references clean
  strings in the input. It checks escapes and surrogate pairs when unescaping.
- Validation reuses the session arena. Its scratch arrays hold pending keys
  of open objects and grow on demand. Escaped keys use offsets into a growable
  pool so moving the pool preserves duplicate detection.
- Duplicate keys are checked after escape decoding while sorting object directories;
  equal hashes compare their decoded bytes. Validate-only decodes use the same check over
  a scratch stack without publishing a directory.

### Arena storage and the tape writer

Words, owned text and directories are written by `ctape_writer` into a `block_arena`.
The decoder presizes storage from the input length and charges allocation overlap to the
index budget. Arrays above 32 KiB use direct upstream allocations. Native differential
tests compare every compact value and its Myna conversion against the previous producer
on the 200-document corpus, including duplicate keys, malformed input and allocation failure.

## Sessions

`session.h` keeps one stage1 structural parser, a padded input buffer and a block arena per
thread-confined session, so a small document costs no native allocation in steady
state (`//json/native:api_test` decodes 10,000 documents with zero index
allocations after warm-up). `td_json_session_decode` copies the input into the
session and writes a *borrowed* `JsonResult` (null owner) that stays valid until
the next call on the session. `td_json_session_retain` moves the document's arena
blocks, large allocations and input buffer into a new owner in O(blocks): node
pointers and input bytes are unchanged. A directoryless document first builds its directories by a checked rescan; allocation failure leaves the borrow live and permits retry. `td_json_session_reset` is an O(1)
native leaf that only invalidates the borrow; the next decode recycles storage,
keeps at most four arena blocks, and drops parsers and input buffers that grew past
1 MiB. `td_json_session_decode_small` is the same decode bounded by
`TD_JSON_CRITICAL_LIMIT` (4 KiB) and declared a leaf for the JVM's critical path.
A failed decode publishes nothing and leaves the session reusable. When a reused
input buffer has room for worst-case UTF-8 expansion plus padding, simdutf converts
UTF-16LE with validation in a single pass and converts Latin-1 without a sizing pass.
Otherwise the session checks exact sizes before allocating. `api.h`
documents the contract; `td_json_decode` does not use a session (no hidden
per-thread state).

### Text arenas

With `TD_JSON_WANT_TEXT`, `session_decode` also writes every key and string once into the
caller's buffer (`tape/native/text_arena.h`, shared with YAML; a post-pass over the finished
tape): Latin-1 when all code points are at most U+00FF, UTF-16LE (even offset) otherwise, with
one `offset << 32 | bytes << 1 | utf16` entry per node in `JsonResult.text_table` (session arena, valid like the borrowed result).
`2 × length + 16` bytes always suffice; `TD_JSON_TEXT_TOO_SMALL` reports a smaller buffer and
leaves the session reusable. Java's `TruffleSink` builds `TruffleString`s over that array without
copying.

### Streams

`stream.h` (`td_json_stream_*`) decodes whitespace-separated documents (NDJSON, JSON Lines,
concatenated JSON) one at a time into a session, with the carry-over contract of YAML's
`td_yaml_stream_*`. `stream_feed` copies into a carry-over buffer of at most
`2 × max_document_bytes` and returns the bytes it accepted (fewer: drain with `stream_next`, then
feed the rest). Each region runs through the stream's own stage1 parser in partial or final streaming mode (batch at least the maximum document). Structural sentinels identify complete roots and the incomplete tail; delivered bytes are dropped and the tail moves to the front. Stage2 validates each root before publication. Until `stream_finish`, a region never ends
inside a UTF-8 sequence and a root number or literal touching the end is held back. Each document's
bytes are copied into the session's input buffer, which becomes its region, so a borrowed document
survives later feeds and `session_retain` works as for `session_decode`. Only whitespace separates
documents; a BOM is skipped only at the
start of the stream. Document-level errors can be skipped with `stream_skip`; stage-1 errors
(invalid UTF-8, raw control bytes) fail a whole batch and cannot.

## Limits and accounting

`storage_limits` caps logical input bytes before copying, and index allocations
before requesting memory. The budget is charged per arena block and per large
allocation, not per node: compact words, directories, owned text
and duplicate-key tables share it, unused block tails count, and the overlap of a
large array and its grown replacement counts toward the peak. Presizing depends
only on the input length and the configured limits, so a document's allocation
sequence (and its exact peak) is reproducible. Myna's node, text and depth limits apply separately; requested depth is
at most 128.

`JsonResult` reports copied and padded input bytes, retained and peak requested
index bytes, the index allocation count, the fixed control allocation, and the
parser's public input capacity. Counts exclude allocator metadata. The parser owns
its scratch allocations; they are not counted, and its input capacity is not
presented as scratch. These limits are not a total native-memory budget.

## Native interface

`api.h` documents status codes and caller obligations. Decode publishes an owning
`JsonResult` only after validation, including a pointer to the immutable compact
descriptor; reads need no further native calls. Callers must check the binding
fingerprint and compact view version before reading those layouts.

Initialize results to zero, never copy their ownership, and release each result on
the same storage; releasing it again is harmless. A live result cannot be
overwritten by another decode. With `td_json_decode`, the input can be discarded
when decode returns. Returned views are invalid after release. Failures map to
argument, limit, allocation, syntax or internal-error statuses; exceptions do not
cross C. Every import uses normal VM transitions (`native_leaf=false`) except the
fingerprint query, the O(1) session reset and the 4 KiB-bounded small session
decode (`bazel/myna_contract.py` pins this set). Thread confinement and invalidation belong to the Java owners,
not to this pointer interface.

## Typed scalar plans

`typed.h` compiles reusable closed-record plans and populates slots directly,
without a generic Myna tape. Plans copy their field names under a name-byte limit
and support up to 64 fields with separate presence and null masks,
required/nullable contracts, signed integer ranges, unsigned maxima, decoded UTF-8
byte limits, UTF-16/code-point length bounds, and exact binary32 representability.
Integer kinds require integer JSON syntax; float64 uses checked finite binary64
conversion. Arbitrary-precision numbers belong on the generic path.

Every field is consumed and validated. Escaped duplicates, unknown fields and
trailing input are rejected. Typed strings retain their raw spelling. Results
retain their own input and outlive their plans; a plan must stay alive only during
decoding. Index accounting covers the single slot buffer; parser scratch and plan
construction are separate. The ABI exposes plan creation/release and typed
decode/release, with 80-byte field descriptors and 40-byte slots, published
without copying a second slot array.

The Java side is `JsonPlan`, `TypedRecord`, `TypedArray` and `TypedAccess`, on SVM
through the static bindings and on the JVM through FFM (`JsonDecoder.compile`).

Character-length checks reuse the byte count for ASCII. For other strings
they use the shared `//bazel:unicode` simdutf library used by Rust Buffa. Counting decoded UTF-8 needs no intermediate UTF-16
buffer or Java string.

## Nested and repeated typed plans

A `typed_plan` is a table of closed records (record 0 is the root). The field
code tables are `json.seam` enums and flag sets (`FieldKind`, `FieldFlags`,
`LengthUnit`, `FloatWidth`), generated into `seam.h` and `JsonConstants`. A field of
kind `record` links to another record by `JsonScalarField.child`; the `repeated` flag
marks a repeated field, decoded from a JSON array whose elements each satisfy the
field's scalar contract (elements are never null; `nullable` applies to the array
itself). Plans that are recursive or nest deeper than 32 records are rejected at
creation, so decoding recursion is bounded by the plan, not the input. Field
descriptors are 88 bytes; `td_json_plan_create` takes `JsonRecordPlan` entries
that partition the field table in order.

`typed_document` writes one slot arena and one record table of
`JsonRecordEntry {present, nulls, slots, plan}`, both charged to `index_memory`.
Root slots start at 0. A record slot holds its child entry index; a repeated slot
holds `(first << 32) | count`, indexing the slot arena for scalar elements or the
record table for record elements, whose entries are reserved contiguously before
any element decodes. Unknown, duplicate, missing, null, type-mismatched and
trailing input are rejected at every level. Plans without a record field publish
the root entry from result control storage, so flat results still make exactly one
index allocation. `//json/native:typed_test` injects a failure at every arena
growth and checks that each unwinds with no retained bytes under ASan/UBSan.

## Tests

```sh
bazel test //json/native:test //json/native:legacy_test //json/native:api_test //json/native:stream_test //json/native:typed_test //json/native:unicode_test
bazel test //json/tests:jvm          # JVM FFM backend
bazel test //json/tests:native_test  # SVM, manual, Linux x86-64 via RBE
```

Native tests cover malformed values, trailing input, escaped duplicate keys, exact
huge exponents, number classification, decoded Unicode, raw lexical text, adopted
and copied input, independent documents, container offsets, node/text/depth
limits, integer and length boundaries, all 64 presence bits, and result/plan
release order. Allocation checks inject failure at every index allocation,
including the adopted path, constructor failure and invalid input; `stream_test` checks that
10,000 documents fed in chunks of 1, 7, 64, 4,096 and 1,000,000 bytes (and with batches smaller
than the buffer) decode to exactly the tapes of per-document decodes, and injects failure at every
stream and session allocation. Run them under
both sanitizers, which instrument the adapter and simdjson:

```sh
bazel test //json/native:all //tape/native:all \
  --copt=-fsanitize=address,undefined --copt=-fno-sanitize-recover=all \
  --linkopt=-fsanitize=address,undefined
```

The SVM target links `//json/native:svm`: the C ABI and the shared tape's simdutf
transcoder (`td_tape_utf8_to_utf16`). `SvmTape` uses it for non-ASCII strings of at least
256 bytes; JSON images no longer link the Myna Rust bridge. Compiled-read gates cover typed
primitive reads, generic member reads, interop reads and export loops each require
observed compiled execution with performance warnings as errors, Graal graphs of at
most 10,000 nodes, ASTs of at most 192 nodes, and at most 0.05 Java bytes per
iteration. The typed and generic gates also require compiled reads to fail after
close while a sibling stays valid. These measure retained reads, not parse-time
allocation, native memory, interpreter throughput or parity with a stock parser.

## Structural qualification

Flat scalar plans use immutable schema-key positions and exact byte checks, then the same slot, nullability, range, width and Unicode contracts. Reordered keys, colliding first-byte buckets, long names and escaped names retain checked decoded-key lookup. Completed documents retain no plan or parser lease. Decoded strings replace the prior owned parser string buffer; as before, that text/input memory is separate from the slot-index budget. Repeated fields count elements from the current structural cursor before reserving contiguous slots or records. Scalar arrays can count delimiters at alternating positions. The normal stage2 walk checks every element before publication.

`typed_stage2_test` compares scalar, nested and repeated inputs with the previous typed writer; `typed_probe` is the same-process scalar pair. `isa_probe` generates target-attributed AVX2/AVX-512 walk instantiations from the exact production source, checks each against baseline, then measures each tier. These wider kernels are test-only: unclemax did not clear the required 3% improvement, so portable production kernels remain selected.

Structural reservations account for the complete index plus at most one extra word per open container, including malformed prefixes. Directoryless pending-key scratch grows only on shape misses; initial decoded-text capacity is bounded and escape reservations end at the following structural index. The speculative stream path still requires complete worst-case capacity before trying an extent hint. None of these changes alter compact word widths or the logical memory lower bound.
