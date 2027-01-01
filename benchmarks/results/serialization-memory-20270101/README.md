# Java serialization memory, January 1, 2027

## Native Image

Both the plan and the session led Kryo by the median paired latency on all 12 operations. The session led on all three process medians for every case. The closest comparison was the Unicode read at 1.07×. For the ordinary plan, the row read fell behind in one noisy process and led overall at 1.38×.

The session allocated **13,928 bytes** for one read and one write of all six fixtures, down **27.5%** from the previous plan's 19,208 bytes. The new shareable plan used 17,288 bytes. Kryo used 11,840 bytes. These totals sum the twelve per-operation allocation medians with equal weight for each operation.

| Operation | Previous plan | Plan | Session | Kryo |
| --- | ---: | ---: | ---: | ---: |
| ASCII write | 1,104 B | 1,104 B | 368 B | 368 B |
| Unicode read | 2,200 B | 2,200 B | 1,040 B | 1,040 B |
| Unicode write | 1,272 B | 1,272 B | 592 B | 568 B |
| Row write | 384 B | 152 B | 152 B | 24 B |
| Cycle write | 392 B | 160 B | 160 B | 24 B |
| 32-row batch read | 2,408 B | 2,192 B | 1,800 B | 936 B |
| 32-row batch write | 2,360 B | 1,256 B | 864 B | 176 B |

The session writes each fixture with just the owned output array on this build. Java object streams carry the class description. The 850-byte batch output alone exceeds Kryo's entire 176-byte allocation for a 166-byte registered stream. Kryo allocated less on nine operations and tied on the other three. The plan is substantially faster than the session on ASCII writes.

Peak RSS favored the isolated TruffleData session at one, 1,024 and 4,096 repetitions per operation. At 16,384 repetitions, Kryo led by 2.53 MiB. With every peer loaded in the shared harness, session RSS fell by 5.28 MiB versus the baseline at 1,024 repetitions. It was effectively unchanged at the two larger sizes.

## HotSpot

The session led Kryo in 11 of 12 paired latency comparisons. Unicode writes were slower, with 607 ns for the session and 413 ns for Kryo. The ordinary plan's Unicode and byte-array reads were close to Kryo. The session and the plan both led SmallRye on all 12 operations on each runtime.

## What changed

The Java stream still carries the class descriptors. Each read builds an owned graph, and each write returns a fresh byte array. No stream class is loaded by TruffleData and no deserialization hook runs.

* The flat reader can resolve single-object self-references without allocating a handle table. It pre-sizes the list for a matched row array. The writer uses a decoded size as a bounded capacity hint, checks every variable-length write and falls back to normal traversal for changed shapes, edits or aliases. Stream bytes are never retained.
* Flat-object and byte-array writers emit big-endian values directly into the output array. This avoids temporary buffer wrappers and the final trim copy on exact matches.
* [`Plan.newSession()`](../../../docs/JVM_SERIALIZATION.md#reusing-scratch-space) provides a bounded, thread-confined workspace. The session clears references and temporary characters after use. It has no effect on the lifetime of results. The immutable plan remains available directly.
* An early candidate counted and wrote characters using `String.charAt`. It reduced allocation, but lost the Native Image lead over Kryo on both ASCII and Unicode writes. The final plan keeps the bulk string path, and the optional session reuses character storage.

## Procedure

The [harness](../../serialization/README.md#allocation-and-peak-rss) describes the six fixtures, the byte-for-byte and identity checks and the commands to repeat the measurements. The machine was a shared Apple M5 Max running macOS 26.6.2. All images used GraalVM CE 25.7.0-dev+2.1, O2, the compatibility architecture, Serial GC, a 256 MiB maximum heap and no PGO. The registered Kryo 5.7.1 setup still uses reference tracking and reusable buffers. Its writer returns an owned copy. SmallRye Serial 1 remains in the latency comparison. The JVM uses the same heap limit and its default GC.

### Peak resident memory

Each process ran all 12 cases, with the indicated repetition count **per case**. The parent collected the high-water mark from the operating system with `wait4`. RSS includes startup and the collector's use of heap pages. Peaks need not scale linearly with allocation. Neither an RSS delta nor an executable's file size measures retained object size.

* [Separate images](isolated.csv) used a TruffleData image of 4,970,824 bytes and a Kryo image of 11,835,992 bytes. Both used the same driver, read their own pre-generated streams, checked each round trip and retained only the latest operation result in addition to the fixture inputs. Each table entry is the median peak from six fresh processes. The plan and session used the same TruffleData image.
* [Shared harness](shared.csv) runs all peer preflight checks before the measured operations for each shape. The target engine alone then performs the fixed work. Each entry is the median peak across eight processes, rotating the launch order. The baseline uses the earlier codec and benchmark image. Compare within each table.

### Latency and allocation

The [baseline samples](before/kryo-probe.csv) pair the previous plan with Kryo on Native Image. The [new samples](kryo-probe.csv) rotate the ordinary plan, session, Kryo and SmallRye on both Native Image and HotSpot. Before and after images ran alternately by process pair. Each runtime has three process forks, four warmup windows of at least 60 ms per case and eight measured windows of at least 80 ms. The host experienced intermittent heavy load during the second and third native runs. All samples are included.

Cells show median **ns/op / allocated bytes/op** over 24 windows. Ratios use paired times from the same round and process in the new executable. Values above 1 favor TruffleData. Parentheses show the range of the three process medians. These are local measurements with no confidence interval. Use the before column for allocation changes. The two images have different engine rotations and absolute times were sensitive to machine load.

The working tree was based on `8c667d5e0d02c75a3c5c0a3a6f0bf04ac05237c8`. The [preceding capture](../serialization-kryo-20270101/README.md#reproduce) identifies the baseline artifacts. The JVM jar changed from SHA-256 `5f8b1f06ac2183871577c001b28a56873bae2711603511a07dc73f88c1ec8b82` to `e981630db1b85e134a594d293550faca95f3f0da0766cbb4e7c6d5c8ff51a9b0`. Local storage was constrained, so the candidate used the repository's cached JavaBuilder options with the same processors and the runner's `--jvm-jar` override. The other jars were unchanged. The comparison executable reported dependency metadata warnings and passed the fixture checks. The isolated Kryo image also printed a warning about its use of `sun.misc.Unsafe` during initialization.

Run the following at the repository root to validate the data and regenerate the tables.

```sh
python3 benchmarks/serialization/memory_summary.py benchmarks/results/serialization-memory-20270101
```

### Separate images, peak MiB

| Repetitions per case | session | plan | kryo |
| ---: | ---: | ---: | ---: |
| 1 | 8.76 | 8.77 | 11.76 |
| 1,024 | 22.48 | 25.78 | 23.43 |
| 4,096 | 56.50 | 56.50 | 58.47 |
| 16,384 | 67.48 | 73.53 | 64.95 |

### Shared benchmark executable, peak MiB

| Repetitions per case | session | plan | kryo | baseline |
| ---: | ---: | ---: | ---: | ---: |
| 1 | 17.77 | 17.77 | 17.77 | 17.80 |
| 1,024 | 31.45 | 34.78 | 29.42 | 36.73 |
| 4,096 | 64.66 | 64.56 | 64.56 | 64.59 |
| 16,384 | 76.20 | 75.73 | 70.18 | 76.27 |

### SVM time and allocation

| Case | Operation | Before | Plan | Session | Kryo | SmallRye | Kryo / plan | Kryo / session |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| text | decode | 107 / 376 | 49 / 376 | 52 / 376 | 284 / 376 | 1,023 / 1,608 | 5.85 (5.80–6.00) | 5.54 (5.47–5.70) |
| text | encode | 130 / 1,104 | 76 / 1,104 | 334 / 368 | 765 / 368 | 2,219 / 2,384 | 10.44 (10.26–11.43) | 2.35 (2.17–2.45) |
| unicode | decode | 1,273 / 2,200 | 646 / 2,200 | 792 / 1,040 | 832 / 1,040 | 1,788 / 3,648 | 1.32 (1.20–1.40) | 1.07 (1.01–1.13) |
| unicode | encode | 1,384 / 1,272 | 849 / 1,272 | 878 / 592 | 1,154 / 568 | 3,072 / 2,832 | 1.41 (1.29–1.52) | 1.26 (1.18–1.36) |
| bytes | decode | 266 / 4,224 | 176 / 4,184 | 184 / 4,184 | 253 / 4,104 | 641 / 8,672 | 1.29 (1.25–1.39) | 1.32 (1.25–1.46) |
| bytes | encode | 305 / 4,184 | 229 / 4,136 | 234 / 4,136 | 357 / 4,112 | 896 / 14,024 | 1.47 (1.41–1.73) | 1.48 (1.45–1.89) |
| record | decode | 90 / 152 | 282 / 128 | 219 / 128 | 342 / 56 | 4,106 / 2,688 | 1.38 (0.94–1.48) | 1.38 (1.38–1.39) |
| record | encode | 89 / 384 | 84 / 152 | 78 / 152 | 201 / 24 | 3,147 / 2,560 | 2.65 (2.41–2.67) | 2.63 (2.21–2.96) |
| cycle | decode | 92 / 152 | 78 / 128 | 90 / 128 | 124 / 56 | 1,573 / 2,688 | 1.40 (1.40–1.47) | 1.39 (1.33–1.44) |
| cycle | encode | 98 / 392 | 53 / 160 | 55 / 160 | 151 / 24 | 1,639 / 2,568 | 2.72 (2.60–2.92) | 2.64 (2.60–2.75) |
| batch | decode | 1,379 / 2,408 | 1,417 / 2,192 | 1,460 / 1,800 | 3,045 / 936 | 7,851 / 15,192 | 2.16 (2.06–2.46) | 2.05 (2.00–2.35) |
| batch | encode | 1,227 / 2,360 | 1,322 / 1,256 | 1,279 / 864 | 3,301 / 176 | 11,061 / 9,840 | 3.24 (2.94–4.07) | 2.99 (2.07–3.21) |

### JVM time and allocation

| Case | Operation | Plan | Session | Kryo | SmallRye | Kryo / plan | Kryo / session |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| text | decode | 40 / 392 | 40 / 392 | 113 / 392 | 389 / 1,592 | 2.60 (1.29–2.87) | 2.81 (2.20–2.96) |
| text | encode | 74 / 1,112 | 99 / 376 | 241 / 376 | 549 / 2,000 | 3.14 (2.96–4.26) | 2.34 (2.27–2.42) |
| unicode | decode | 449 / 2,232 | 403 / 1,064 | 446 / 1,064 | 768 / 3,640 | 1.00 (0.94–1.16) | 1.12 (1.11–1.17) |
| unicode | encode | 607 / 1,288 | 607 / 600 | 413 / 576 | 779 / 2,448 | 0.66 (0.63–0.68) | 0.68 (0.62–0.71) |
| bytes | decode | 233 / 4,208 | 189 / 4,208 | 226 / 4,112 | 512 / 8,696 | 1.01 (0.96–1.04) | 1.08 (1.07–1.51) |
| bytes | encode | 243 / 4,144 | 220 / 4,144 | 327 / 4,120 | 726 / 14,040 | 1.34 (1.27–1.61) | 1.36 (1.22–1.50) |
| record | decode | 47 / 112 | 50 / 112 | 76 / 80 | 982 / 2,856 | 1.59 (1.21–1.63) | 1.48 (1.43–1.62) |
| record | encode | 35 / 160 | 35 / 160 | 77 / 32 | 568 / 2,512 | 2.20 (1.27–2.30) | 2.23 (1.53–2.28) |
| cycle | decode | 59 / 112 | 60 / 112 | 95 / 80 | 1,154 / 2,856 | 1.61 (0.81–1.84) | 1.63 (1.43–1.98) |
| cycle | encode | 40 / 168 | 46 / 168 | 101 / 32 | 651 / 2,520 | 2.31 (2.25–2.43) | 2.11 (1.43–2.36) |
| batch | decode | 1,162 / 2,744 | 1,190 / 2,344 | 1,753 / 1,216 | 8,568 / 14,960 | 1.98 (1.43–2.30) | 1.94 (1.67–1.97) |
| batch | encode | 1,559 / 1,272 | 1,912 / 872 | 3,475 / 184 | 7,844 / 8,104 | 2.13 (1.85–3.01) | 1.69 (1.62–2.79) |
