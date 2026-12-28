# Arrow IPC on macOS Arm64

Local exploratory Native Image comparison on an Apple M5 Max, macOS 26.6.2,
2026-12-28. The source was the Arrow worktree on TruffleData `777cce0f`.
Apache Arrow Java 20.0.0 used the Unsafe allocator. Both images used the
repository's GraalVM CE 25.7.0-elide.16 SDK (Java 25.0.5.1+2), O2, compatibility
ISA, serial GC and no PGO. Built locally with upstream Bazel 9.4.0 through
Bazelisk, using the repository's pinned Java, Rust and LLVM toolchains.

A value below 1 means lower time or memory for TruffleData. Each cell gives
the median of five paired TruffleData / Arrow Java ratios. Reference validation
changes between tables. TruffleData checked all columns on every decode, even
when only four IDs were read. RSS is whole-process peak resident memory, including
input and startup. Output arrays and input batches are reused for encode.
These are hot repeated streams, each with one batch and four columns. The scan
materializes text and hashes every value. Neither image runs guest code here.

Read the [harness and reproduction commands](../../comparison/arrow/README.md).
[Default reader](default.json) and [validation enabled](full.json) retain the
fork order, elapsed windows, thread heap counters, RSS, checksums, binary and
harness hashes. The local hostname is omitted. All inputs and outputs passed
cross-reading. No host affinity was available. These observations cover a
single machine and a single reference library.

## Arrow Java default reader

| Input | Rows | Decode time | Scan time | Encode time | Decode RSS | Scan RSS | Encode RSS |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| ascii | 32 | 0.2261 | 0.3016 | 0.1844 | 0.2083 | 0.3235 | 0.1637 |
| ascii | 1,024 | 0.2372 | 0.3841 | 0.2433 | 0.4453 | 0.5607 | 0.4552 |
| ascii | 65,536 | 0.2664 | 0.4022 | 0.5194 | 0.5554 | 0.7746 | 0.5881 |
| mixed | 32 | 0.2425 | 0.4492 | 0.1857 | 0.2083 | 0.5602 | 0.1636 |
| mixed | 1,024 | 0.6811 | 0.5509 | 0.3418 | 0.4613 | 0.8289 | 0.4711 |
| mixed | 65,536 | 2.4319 | 0.5353 | 0.9489 | 0.5583 | 0.8503 | 0.5962 |
| long | 32 | 0.8344 | 1.1933 | 0.2653 | 0.4453 | 0.8720 | 0.4534 |
| long | 1,024 | 3.5207 | 1.2365 | 0.6007 | 0.5405 | 0.8720 | 0.5625 |
| long | 65,536 | 4.1685 | 0.9553 | 0.8299 | 0.6534 | 0.7382 | 0.7350 |

## Arrow Java with batch validation enabled

| Input | Rows | Decode time | Scan time | Encode time | Decode RSS | Scan RSS | Encode RSS |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| ascii | 32 | 0.1153 | 0.2030 | 0.1792 | 0.2047 | 0.3184 | 0.1634 |
| ascii | 1,024 | 0.0082 | 0.1973 | 0.2395 | 0.1565 | 0.4074 | 0.4503 |
| ascii | 65,536 | 0.0016 | 0.1979 | 0.4902 | 0.1898 | 0.7417 | 0.4166 |
| mixed | 32 | 0.1248 | 0.2826 | 0.1901 | 0.2050 | 0.5509 | 0.1634 |
| mixed | 1,024 | 0.0234 | 0.3136 | 0.3101 | 0.1565 | 0.8150 | 0.4658 |
| mixed | 65,536 | 0.0190 | 0.2664 | 0.8682 | 0.1980 | 0.8489 | 0.4401 |
| long | 32 | 0.0692 | 0.4848 | 0.2391 | 0.2454 | 0.8575 | 0.4506 |
| long | 1,024 | 0.0579 | 0.5369 | 0.6313 | 0.3021 | 0.8457 | 0.5362 |
| long | 65,536 | 0.0679 | 0.4113 | 0.8431 | 0.5661 | 0.7336 | 0.6818 |

## Interpretation

Retained-batch encode and process peak RSS favored TruffleData in every cell.
With Arrow Java's optional validation disabled, reading four IDs cost more on
the 65,536-row mixed stream and the two larger long-text streams. Full scans
also cost more for long text at 32 and 1,024 rows. The checked decoder must
read and validate even unprojected strings. Further profiling should separate
the UTF-8 scan, boundary checks and string materialization. The default reader
and validation-enabled reader represent different amounts of work.

[Paired development probes](ab.json) compare the final TruffleData image to
two local earlier images with the same process and window settings, alternating
the first image in each pair. Each pair stores earlier then final. For decode,
`pre-ascii` already used the retained writer and still checked ASCII boundaries
per row. The final ASCII reduction used 0.25× the prior time at 65,536 rows.
For encode, `baseline` repeated UTF-8 validation on immutable batches and
walked nulls row by row. The final image reused validation and visited the
null bits in each bitmap byte. It took 0.17× the initial time on the largest
long-text input. The early images are identified by hashes and were never
released. These development comparisons include rebuild variation.

## Correctness and allocation checks

The pinned Banda 9.4.0-trufflestar.6 rerun passed all nine focused Bazel targets.
The comparison executables matched the recorded hashes. In the separate compiled
read test, `//arrow/tests:native_test` measured 40 thread heap bytes per million
loop iterations for each of the typed and guest paths. On HotSpot,
`//arrow/tests:jit` measured 24.000024 and 48.000024 bytes per iteration,
respectively. A typed iteration reads four fields. A guest iteration reads a
row, its binary column and one byte. These counters exclude native allocations.

Both Apache Arrow Java directions passed. PyArrow 27.0.0 checked 82 further
cases. The final local Arm64 ASan run passed nine Rust tests and the 45-second
cargo-fuzz campaign completed 1,090,314 executions. Linux x86-64, Linux Arm64
and Intel macOS were cross-builds of the Rust library only. No cross-platform
performance inference follows from these results.
