# Arrow IPC validation and string materialization

TruffleData had lower median elapsed time in all 27 comparisons on the
[original nine streams](../arrow-macos-arm64-20261228/README.md), including
the five earlier losses. Adding unrelated multilingual strings exposed three
losses to the default reader. Across all twelve inputs, TruffleData led
10/12 projected decodes, 11/12 full scans and 12/12 retained encodes against
Apache Arrow Java 20.0.0 with its default settings. With its optional batch
validation enabled, TruffleData led 36/36. Median whole-process peak RSS was
lower in all 36 cells in each mode.

This is one Mac and one competing library. Both Native Images consumed
identical uncompressed single-batch heap arrays. Decode includes four ID
reads. Scan adds typed reads and hashes materialized strings. Encode writes
from a retained batch into a reusable caller array. TruffleData validates
even unprojected strings on every decode. Arrow Java's default reader
omits optional batch validation. Its channel copies input to Arrow-managed
memory. Neither benchmark runs a guest.

## Reproduce

Use the [paired harness and CodSpeed commands](../../comparison/arrow/README.md).
This local run used CodSpeed CLI 5.8.3 with uploads and profiling disabled,
macOS 26.6.2 on an Apple M5 Max, the Arrow worktree on `777cce0f`, pinned
Banda 9.4.0-trufflestar.6 through Bazelisk and GraalVM CE 25.7.0-elide.16.
Both images used O2, compatibility ISA, serial GC, no PGO and `-Xmx256m`.
The macOS scheduler controlled placement. Remote builds were in progress.
Treat small differences as host-specific observations.

Tables give median paired TruffleData / Arrow Java ratios across five
alternating process pairs. Lower than 1 favors TruffleData. Each process
warms up for three windows, then times five windows of the same stream.
RSS includes startup, file input, preparation and output I/O. The
[default](default.json) and [validation-enabled](full.json) reports preserve
the executable and input digests, paired order, window times, thread
heap deltas, RSS and cross-reader checks. Local hostnames are omitted.

## Arrow Java default reader

| Input | Rows | Decode | Scan | Encode | Decode RSS | Scan RSS | Encode RSS |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| ascii | 32 | 0.229 | 0.312 | 0.171 | 0.210 | 0.326 | 0.165 |
| ascii | 1,024 | 0.232 | 0.392 | 0.226 | 0.449 | 0.563 | 0.459 |
| ascii | 65,536 | 0.255 | 0.406 | 0.490 | 0.559 | 0.776 | 0.593 |
| mixed | 32 | 0.239 | 0.430 | 0.178 | 0.210 | 0.563 | 0.165 |
| mixed | 1,024 | 0.378 | 0.542 | 0.326 | 0.465 | 0.831 | 0.475 |
| mixed | 65,536 | 0.993 | 0.515 | 0.914 | 0.562 | 0.851 | 0.600 |
| long | 32 | 0.332 | 0.298 | 0.240 | 0.449 | 0.507 | 0.458 |
| long | 1,024 | 0.730 | 0.244 | 0.632 | 0.545 | 0.473 | 0.567 |
| long | 65,536 | 0.805 | 0.143 | 0.854 | 0.654 | 0.703 | 0.735 |
| varied | 32 | 0.846 | 1.102 | 0.253 | 0.455 | 0.874 | 0.464 |
| varied | 1,024 | 3.496 | 0.870 | 0.611 | 0.546 | 0.546 | 0.570 |
| varied | 65,536 | 4.129 | 0.831 | 0.857 | 0.655 | 0.659 | 0.737 |

## Arrow Java with batch validation enabled

| Input | Rows | Decode | Scan | Encode | Decode RSS | Scan RSS | Encode RSS |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| ascii | 32 | 0.114 | 0.203 | 0.180 | 0.207 | 0.320 | 0.165 |
| ascii | 1,024 | 0.008 | 0.196 | 0.219 | 0.158 | 0.408 | 0.453 |
| ascii | 65,536 | 0.002 | 0.193 | 0.483 | 0.191 | 0.743 | 0.419 |
| mixed | 32 | 0.120 | 0.258 | 0.185 | 0.207 | 0.553 | 0.164 |
| mixed | 1,024 | 0.013 | 0.306 | 0.334 | 0.157 | 0.817 | 0.469 |
| mixed | 65,536 | 0.007 | 0.258 | 0.880 | 0.199 | 0.849 | 0.442 |
| long | 32 | 0.025 | 0.128 | 0.233 | 0.247 | 0.498 | 0.454 |
| long | 1,024 | 0.011 | 0.102 | 0.631 | 0.304 | 0.458 | 0.541 |
| long | 65,536 | 0.013 | 0.062 | 0.855 | 0.566 | 0.699 | 0.682 |
| varied | 32 | 0.059 | 0.483 | 0.247 | 0.250 | 0.858 | 0.460 |
| varied | 1,024 | 0.022 | 0.374 | 0.600 | 0.295 | 0.530 | 0.540 |
| varied | 65,536 | 0.023 | 0.364 | 0.842 | 0.573 | 0.655 | 0.687 |

## Close cases and remaining gaps

* On the 65,536-row mixed stream, two of five decode pairs still favored
  Arrow Java. An additional [15 pairs](mixed-65536.json) favored TruffleData
  in 12 decodes with a median ratio of 0.937. The five-pair median of 0.993
  was close to parity.
* A separate [15-pair check](varied-32.json) confirmed the small varied scan
  loss in 14 of 15 pairs. Its median ratio was 1.099. The two larger varied
  scans favored TruffleData. The two larger varied projected decodes cost
  3.50× and 4.13× the default reader time. Unrelated labels require full
  UTF-8 validation even when the caller reads only IDs.
* The full-validation control affects the reference reader. Its encode
  stage prepares the input before timing. It measures the same retained
  writer as the default control.

## Changes from the initial image

[Five paired development runs](ab.json) compare the original TruffleData
image, verified by SHA-256, to the final one. Input hashes and checksums
match the comparison above. The first process alternated between the two
images. Each window repeated a stream
`clamp(floor(3 MiB / input bytes), 2, 2048)` times. These probes used the same
CodSpeed wall-time mode, Java heap limit and window counts. The Java heap
counter omits native allocation. The encoder was unchanged.

| 65,536 rows | Decode final / initial | Scan final / initial |
| --- | ---: | ---: |
| ASCII | 1.002 | 1.019 |
| Mixed with nulls | 0.360 | 0.974 |
| Repeated long labels | 0.189 | 0.147 |
| Varied long labels | 0.995 | 0.852 |

The largest ASCII scan took 1.9% longer than in the original image in this
sample. The repeated-label path validates one complete multilingual prefix,
compares bytes exactly on every nonempty row and checks the ASCII suffix.
The Java batch reuses one decoded prefix after a byte comparison. For
large mixed-width text without a shared prefix, a separate conversion path
reuses bounded batch-local UTF-16 scratch. On the largest varied scan,
measured Java heap use fell from 3,901 to 1,482 bytes per row. A prototype
that used the conversion path on small inputs slowed the 32-row varied scan
and was discarded. Closing a batch releases its prefix and scratch buffer.
The codec rechecks every borrowed input, even when the array is reused.

## Verification

The focused macOS gates passed, including JVM and Native Image compiled
reads, the Arrow Java oracle and both writer directions. The Native Image
allocation test measured 40 thread heap bytes per million typed iterations
and per million guest iterations. HotSpot measured 24.000024 and 48.000024
bytes per iteration respectively. PyArrow 27.0.0 checked 82 cases. Rust
ASan passed ten tests and the 45-second local Arm64 fuzz campaign completed
975,559 executions including generated UTF-8 columns with offset and payload
mutations. All ten Cargo tests also passed under Rosetta for Intel macOS and
on Linux Arm64 in Docker using a cross-linked release test executable. These
are correctness checks. The timing and peak RSS tables cover macOS Arm64 only.

A Cargo release assembly check with rustc 1.101.0-beta.4 showed the
64-byte comparison loop in `long_labels` using four 128-bit XOR/OR lanes.
Both Arm64 targets emitted NEON `eor` and `orr`. Both x86-64 targets emitted
XMM `xorps`/`orps` and `pxor`/`por`. To inspect the code for an installed
target, run the following command and look for `long_labels` in the resulting
assembly under `target/<triple>/release`.

```sh
cargo rustc --locked --release --target aarch64-unknown-linux-gnu \
  -p truffledata-arrow --lib -- --emit=asm
```

## CodSpeed integration

All eight focused Linux x86-64 Bazel tests passed on BuildBuddy, including
the complete benchmark smoke test. Each of the twelve Arrow process-memory
commands also returned its manifest checksum in a local Ubuntu 24.04 container.

[Five local hook replays per case](simulation.json) used the same Linux
Native Image under Docker Desktop x86-64 emulation on this Mac. Each run
produced exactly one matching positive instruction count and the expected
checksum. 10 of 12 cases had identical counts across all five runs. The
largest spread, calculated as `100 × (max / min − 1)`, was 0.0518%.

The replay used the CodSpeed CLI 5.8.3 Callgrind executor
(`valgrind-3.26.0.codspeed14`) directly with address randomization enabled.
Docker denied the simulation launcher's `setarch` request and the 5.2.1
memory tracker's eBPF load. The raw instruction counts are local checks
on instrumentation and repeatability. There are no uploaded scores or
CodSpeed memory profiles here. CI retains its existing runner pin.
