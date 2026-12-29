# Apple silicon adoption results · 29 December 2026

The [first capture](../arm64-20261229/) led to three changes. Generated
protobuf contracts reuse immutable type definitions. HTTP heads store four
fields inline. The JSON benchmark guest uses per-expression conversion
caches for planned records. The JSON change belongs to the consumer.
Applications must adopt that access pattern to get the benefit.

| Native Image workload | ns per item, before → after | Instructions, before → after | Peak MiB, before → after |
|---|---:|---:|---:|
| Protobuf build-time bind and read | 3,183 → 689 | 84,476 → 22,243 | 64.59 → 30.24 |
| Protobuf runtime bind and read | 11,836 → 7,726 | 307,824 → 210,516 | 95.66 → 81.53 |
| JSON build-time wrapper, compiled read | 178.54 → 42.89 | 6,507 → 1,505 | 130.98 → 135.48 |
| JSON build-time wrapper, ingest | 808.36 → 670.72 | 23,878 → 19,818 | 65.13 → 65.08 |
| HTTP/1 intact 106-byte response | 51.54 → 43.99 | 1,991 → 1,707 | 7.11 → 7.08 |
| HTTP/1 GET in 32-byte fragments | 27.19 → 26.99 | 1,126 → 1,112 | 7.09 → 7.09 |

Numbers are process medians. Ratios below are medians of paired ratios,
with observed ranges in brackets. A range crossing 1 leaves the direction
unresolved. The Mac ran 3,224 scored processes with GitHub Actions and BuildBuddy
offline. Both services were restored and verified ready. The score images used GraalVM CE 25.7.0-elide.16, -O2 and no PGO,
built on the development Mac. Measurements used one M5 Ultra running
macOS 27.3.1. The scheduler chose the cores. Instructions include system
work during the measured interval. Peak RSS covers the whole process.
Keep these results separate from Linux and from stand-alone Rust timings.

## Protobuf

[12 pairs](binding/summary.json.gz) compare each generated decoder to
its own `-before` image. Opening a build-time plan, binding the accessor,
decoding and reading one message in a warm context took 0.216× the old
time [0.215, 0.289]. The runtime path took 0.653× [0.646, 0.699].
With both changes in place, build-time took 0.089× runtime on this case.

The [profile](binding/profiles.json.gz) put construction of field plans
at the top of the original build-time path with 100 of 766 self samples.
The new profile is led by varint and string decoding. Generated schema
identity can settle an individual match. Structural comparison remains for
other definitions, and reachable child contracts are still checked.
Every model retains independent storage, decoding limits and row identity.
Regenerate contracts to pick up the new definitions.

Reuse did not improve. Build-time resident decode moved from 587 to 590 ns
[0.997, 1.011] and compiled read from 16.41 to 16.44 ns [0.988, 1.015].
Compiled read peak RSS increased from 77.30 to 77.88 MiB. Both images
[allocated one Java byte per row](binding/memory.json.gz) in that loop.

## JSON

[Eight pairs](dispatch/summary.json.gz) compare the default planned
reader against `-shared` on the same image. Each evaluates the same ten
member reads. The build-time wrapper took 0.241× the shared reader's
compiled time [0.234, 0.245] and 0.231× the instructions. Its 4.50 MiB
RSS increase is accepted for this change. Runtime wrappers moved from
179.47 to 42.91 ns with a similar RSS increase. [Graph and allocation
checks](graph.log.gz) passed for 34 compilations and 13 allocation cells.
Both planned wrappers allocated 237 Java bytes per row in the compiled loop.

The new wrapper beat all five available external tree readers on compiled
time and instructions. The nearest was Jackson at 49.80 ns and 1,812
instructions. Jackson used about 42 MiB. On ingest the wrapper still
trailed fastjson2 at 571 ns. The schema-specific projection at 440 ns,
12,855 instructions and 32.84 MiB beat all six available ingest rivals
on all three metrics. simdjson-java was unavailable. Opening a build-time
plan and reading once took 1,525 ns versus 2,961 ns for runtime binding.

## HTTP

[16 pairs](heads/summary.json.gz) compare four compact fields with the
original two wide fields. The 16 KiB head limit bounds each 16-bit offset.
The C ABI still exports 32-bit words. The four-field response avoids
spilling to the heap. It took 0.853× baseline time [0.810, 0.880].
The matched httparse took 53.03 ns and 1,743 instructions. The RSS
difference was only a few pages. Fragmented GET retired 14 fewer
instructions with overlapping timings [0.881, 1.034].

The [eight-pair control matrix](controls/summary.json.gz) includes all
18 HTTP/1 workloads plus the HTTP/2 DATA prefix. The 32-byte-fragment
POST took 14.2% less time. Intact 1,817-byte requests and 1,821-byte
responses were **2.9% and 1.8% slower**, using 4.4% and 4.3% more
instructions. Both still beat their matching httparse on time and
instructions. The full comparison includes parsing and destruction,
excluding sockets, bodies and Java snapshots.

Two additional trials were rejected. [Narrowing after validation](late/summary.json.gz)
slowed the fragmented GET by 3.7% and the intact large request by 3.4%.
[Validating then extending in bulk](bulk/summary.json.gz) slowed them by
21.3% and 18.4%. Their full controls are in [matrix](matrix/scoreboard.tsv)
and [bulk-matrix](bulk-matrix/scoreboard.tsv).

## Reproduction

Follow the [Apple silicon commands](../../../docs/BENCHMARKS.md#apple-silicon-companion).
The benchmark base is `fd133ce8`. JSON uses `72b2ac6d`, protobuf
`8c5069c5` and HTTP `26eefe6c`. The generated-code pairing tools are in
`202001c9`. The [protobuf overlay](binding/overlay.patch.gz) is relative
to `72b2ac6d`. For the HTTP adoption runs, use the original wide two-
and eight-field images from the first capture. Use the [four-field source
hashes and exact patches](http-sources.json.gz) to reproduce each trial.
The default capacity sweep from the new tree uses compact offsets throughout.

* `heads` uses `--sweep --scale 3 --forks 16` on `get-60`, `get-32`
  and `response-106`. The two rejected trials also include `headers-1817`
  and `large-1821`. Each full control matrix uses `--sweep --suite http`.
* `dispatch` uses `--split` for mixed ingest, peak and plan-open.
  `binding` uses `--pair-generated --forks 12` for full-plan-open,
  full-resident and full-peak.
* Each manifest pins its inputs. Compressed samples and paired summaries
  preserve every scored fork. The scoreboards select the strongest rival
  separately for each metric, including other TruffleData controls.
* [Diagnostic coverage](profile-coverage.tsv) covers 34 replays with
  25,819 main-thread samples, 67 unresolved leaves and JFR event counts. Diagnostic images
  retained native symbols and frame pointers. Compilation logs identify
  Truffle roots. macOS Native Image lacks Java source debug info here.
  Profiling and allocation replays are separate from timing.
