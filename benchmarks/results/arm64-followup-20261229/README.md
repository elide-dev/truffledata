# Native Image follow-up on Apple silicon · 29 December 2026

Starting from the [adopted stack](../arm64-adoption-20261229/), the biggest
wins came from reusing short JSON strings and validating protobuf ASCII in
blocks. The benchmark inputs, readers and expected results stayed fixed.
These changes are in production code.

| Workload | ns per item | Instructions per item | Peak RSS in MiB |
|---|---:|---:|---:|
| JSON retained build-time wrapper | 42.59 → 17.38 | 1,505 → 673 | 135.48 → 88.69 |
| JSON retained runtime wrapper | 42.86 → 17.43 | 1,505 → 673 | 135.58 → 88.71 |
| Protobuf build-time, full heap input | 590.08 → 548.66 | 19,451 → 18,109 | 128.20 → 132.20 |
| Protobuf build-time, 16 B ASCII | 202.84 → 186.47 | 6,842 → 6,274 | 123.37 → 123.26 |
| Protobuf build-time, 4 KiB ASCII | 2,209.75 → 428.75 | 86,515 → 13,027 | 123.22 → 128.77 |
| Protobuf build-time, 4 KiB mixed Unicode | 5,613.37 → 5,349.35 | 198,588 → 197,939 | 137.29 → 140.88 |
| HTTP 106 B response | 43.70 → 42.11 | 1,707 → 1,611 | 7.08 → 7.08 |
| HTTP 1,817 B request | 420.74 → 412.91 | 15,967 → 15,447 | 7.09 → 7.12 |
| HTTP 1,821 B response | 426.68 → 415.10 | 16,016 → 15,496 | 7.12 → 7.12 |

The table reports process medians. [Same-engine pairs](pairs.tsv) include
ratios calculated inside each fork, with the full observed timing range.
A range crossing 1 leaves the direction unresolved. Each compressed
`summary.json.gz` also compares each candidate against each external rival.
The scoreboard chooses a rival separately for each metric. The
[comparison table](comparisons.tsv) excludes the `-before` images so
the other implementations can be compared directly. It reports the
largest median paired ratio and the worst single ratio across all
eligible rivals. A worst ratio below 1 means every pair favored the new
reader on that metric. This is an observed range for this host.

## JSON

[Ten paired forks](strings/summary.json.gz) exercised the same ten member
reads with the same per-expression caches in both images. The Native Image
owner now keeps a single detached string of up to 128 UTF-16 units, keyed
by absolute slot and cleared on close. It still checks ownership on access
and returns fresh UTF-8 byte arrays. The fixture reads the same small
string on each retained row. Alternating fields and large strings do not
get this reuse.

Build-time retained reads took 0.410× baseline time [0.405, 0.423], 0.447×
the instructions and 0.655× peak RSS. [Java allocation](strings/memory.json.gz)
fell from 237 to 1 byte per row. In the [original profile](strings/profiles.json.gz),
172 of 768 self samples landed in String construction and 90 in the tape
copy. Neither was among the ten largest self counts on the new reader.
Jackson tree took 50.74 ns and 1,812 instructions with 42.48 MiB peak RSS.
The new reader wins on time and instructions and still uses more memory.
The lowest peak RSS among the retained tree and map readers was 42.18 MiB
for dsljson-map.

The extra owner fields cost 8 Java bytes per decode. The mixed wrapper
went from 564 to 572 bytes and projection went from 112 to 120 bytes.
One-shot ingest timing ranges overlapped. Peak RSS rose from 32.89 to
34.10 MiB for projected ingest and from 47.66 to 50.00 MiB for
[scalar build-time ingest](scalar/summary.json.gz). The retained projection
already avoids materializing strings. Its compiled loop stayed near
5.4 ns and 216 instructions.

On mixed ingest the schema projection beat all measured rivals on all
three metrics in every pair. The build-time wrapper still took 20.8%
longer than fastjson2-tree. These are different access patterns. The
scalar control had only Gson streaming as a rival and lost on retained
reads. The simdjson-java vector engine was unavailable on this image.

## Protobuf

[Ten paired forks](text/summary.json.gz) compare the generated readers to
the adopted binding optimization. The decoder scans full words inside
each field until a byte has its high bit set. It then resumes strict UTF-8
decoding, counts UTF-16 units and charges the existing byte budget before
allocating a string. Only proven ASCII uses the direct single-byte copy.

With just the text change, the 4 KiB ASCII build-time reader took 0.193× the previous time
[0.184, 0.197]. Its validator dropped from 636 of 766 self samples to
254 of 751 in the [profiles](text/profiles.json.gz). The matched stock
reader took 315 ns and 8,062 instructions at 87.22 MiB. Java allocation
[stayed at 4,750.5 bytes per row](text/memory.json.gz) in both generated
images, while process RSS rose by 5.40 MiB. The 4 KiB mixed Unicode
workload improved 2.8% on time. Full resident decode plus consumption
fell from 590 to 558 ns with 2.59 MiB more peak RSS.

The [second experiment](varint/summary.json.gz) returned single-byte
varints directly after the region limit check. Relative to the text
change alone, the build-time reader took 1.7% less time on full resident
messages, 2.1% less on sparse and 1.9% less on holdout. All three used
about 1.1% fewer instructions and about 1% more peak RSS. On 4 KiB ASCII
the build-time timing range crossed 1 and the runtime reader slowed
1.46% [1.003, 1.019]. We kept the change for the consistent gains on
whole messages.

The table uses [ten fresh pairs of both changes together](combined/summary.json.gz)
against the adopted stack. On full heap input the build-time reader took
0.930× the old time [0.922, 0.941]. The runtime reader also took 0.930×
[0.915, 0.937]. On 4 KiB ASCII the build-time reader took 0.194×
[0.174, 0.195] and the runtime reader took 0.194× [0.191, 0.198].
The text sizes describe one field in a message. The timed operation
includes decoding and consuming the message. Plans are already open.

The closest remaining time gap to protobuf-java was **3.2% on 16 B
ASCII**. Stock took 181 ns, 5,914 instructions and 79.09 MiB. The
build-time reader took 10.4% longer on full heap messages, 35.9% longer
on 4 KiB ASCII and 99.3% longer on 4 KiB mixed Unicode. Stock led on
instructions and peak RSS in all four groups. In the [final profiles](combined/profiles.json.gz)
varint decoding and retained-byte accounting contributed 93 and 67 of
765 full-heap self samples. On long ASCII the UTF-16 length check and
string construction contributed 280 and 160 of 767 samples.

## HTTP

The parser now checks the header name length before slicing to compare
against `Connection`. Only HTTP/1.0 needs to recognize an explicit
`keep-alive` token. A `close` token still overrides every persistence
preference. No fields or wire checks are skipped.

In [12 focused pairs](retry/summary.json.gz), all six cases retired fewer
instructions. The 106-byte response took 0.965× baseline time
[0.936, 0.975]. The matched httparse took 51.77 ns and 1,743 instructions
with 7.11 MiB peak RSS. The short GET timing ranges crossed 1 for both
intact and 32-byte fragments. The intact large request traded roughly two
pages of RSS for 520 fewer instructions. The
[first trial](heads/summary.json.gz) broke out of the token loop at
`close`. It slowed the two short GETs by about 7% and was rejected.
Its [other twelve cases](fragments/summary.json.gz) ran for eight pairs.

The final parser retired fewer instructions in [all twelve additional
cases](retry-fragments/summary.json.gz) as well. There were only four
pairs per case in this follow-up. The 106-byte response took 5.8% less
time with 32-byte fragments and 1.8% less with 8-byte fragments. The
8-byte GET moved 2.2% slower at the median with a range crossing 1.
RSS changes in these controls were small, at most two 16 KiB pages
between rounded process medians.

Against the [other HTTP implementations](../../http/README.md), time
and instruction counts favored the final parser in every pair on all
18 heads. Five cases also had lower peak RSS in every pair. Two were
12-pair results (`headers-1817` and `large-1821`). The other three
(`post-8`, `cookie-32` and `response-32`) had four pairs and margins of
just a few pages. Responses only have httparse as a matched rival.

## Measurement and reproduction

The [Apple silicon companion workflow](../../../docs/BENCHMARKS.md#apple-silicon-companion)
ran on a 96 GiB M5 Ultra with macOS 27.3.1. GitHub Actions and BuildBuddy
were offline during measurements and both were verified ready afterwards.
The separate build Mac used GraalVM CE 25.7.0-elide.16, `-O2`, no PGO and
the pinned Rust toolchain. JSON and protobuf used `-march=compatibility`
and a 1 GiB heap limit. HTTP measures the full head replay inside a static
Native Image call. It excludes network I/O and body transfer.

The 2,992 scored processes used fixed work, rotating order, validated
results and separate images for the two revisions. Each manifest lists
the exact cases, iteration counts and input or binary digests. Instruction
counts include system work between the two Darwin counter readings.
Lifetime peak RSS includes startup, shared fixtures, warmup and compilation.
The scheduler selected cores. Three first-fork plan-open processes had
under 99% of instructions on the performance cores according to Darwin.
All samples are included. We make no new plan-open speed claim here.

To reproduce the pairs, use `e9ac0f23` for the original images and suffix
their filenames with `-before`. Use `98ad32b5` or later for the driver.
Pass each case from the corresponding manifest with `--case`.

* The [first overlay](main-overlay.patch.gz) records JSON (`abf6f32e`),
  protobuf text (`e557617c`) and the rejected HTTP trial. Use ten forks
  with `--pair-engine` repeated for `simdjson-generic-static`,
  `simdjson-generic-runtime-plan` and `simdjson-generic-projected` for
  mixed JSON. Use `simdjson-static` and `simdjson-typed` for scalar.
* Use `--pair-generated --forks 10` for protobuf. The [varint overlay](varint-overlay.patch.gz)
  uses the text image at `e557617c` as its baseline. The [combined overlay](combined-overlay.patch.gz)
  records both edits in order, through `2b308a2d`, against `e9ac0f23`.
* For HTTP use the four-field build with `--pair-engine batch` and
  `--forks 12 --scale 3` on the six primary cases. Use the default scale
  and the fork counts above on the other twelve. The [final overlay](retry-overlay.patch.gz)
  records the parser in `f32c18d2`. Overlay hashes in the manifests refer
  to the decompressed patch bytes, including the driver changes.

The [42 diagnostic replays](profile-coverage.tsv) ran separately on
symbol-bearing images. All produced JFR execution samples, native memory
peak events, compilation or native logs and macOS stack samples. Of 31,981
main-thread samples, 81 had an unresolved leaf. Truffle roots can be
identified from the same process's compilation log. Inlined Java methods
and individual source lines may be unavailable. Profiles cover selected
cases and never contribute to scores.

The [graph and allocation checks](graph.log.gz) passed for 34 compilations
and 13 allocation budgets. Both [text](consumer-smoke.log.gz) and
[combined](varint/smoke.log.gz) Native Image consumer checks passed all
153 cases. Focused Bazel checks covered JVM and Native Image correctness,
owner lifetime, HTTP C consumers, generated code, allocations and the
benchmark harness. A strict JDK decoder agreed on 231,072 UTF-8 slices,
including 177,436 malformed slices. The HTTP parser passed Rust tests
with and without default features.
