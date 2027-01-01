# Serialization measurements, January 1, 2027

## What won on Native Image

TruffleData beat both registered formats on ASCII writes and 4 KiB byte-array reads. Kryo led on ordinary rows, cycles and batches. Fory read ASCII fastest. TruffleData led SmallRye and the JDK on 11 of 12 operations in the full run. The [Unicode follow-up](#unicode-follow-up) closed the remaining SmallRye gap. The JDK still led on that read.

| Workload | Result from paired windows |
| --- | --- |
| ASCII write | TruffleData took 82 ns. Kryo took 8.81× as long and Fory 4.70× as long. |
| 4 KiB byte-array read | TruffleData took 151 ns. Kryo took 1.18× as long and Fory 1.23× as long. |
| 4 KiB byte-array write | TruffleData and Fory tied. Kryo took 1.29× as long as TruffleData. |
| Row read | Kryo took 86 ns to read 9 bytes, Fory 227 ns to read 12 bytes and TruffleData 464 ns to read a 143-byte Java object stream. |
| Batch of 32 | TruffleData read in 2.74 µs and wrote in 3.27 µs. Both operations beat Fory and trailed Kryo. |

The Java stream includes its own schema. This makes a large difference to the number of bytes processed for small objects. These measurements alone cannot isolate the cost of metadata from the cost of each implementation's checks and object model.

## Scope

This local capture measures complete, independent streams on an Apple M5 Max running macOS 26.6.2. The machine was shared and CPU affinity was unrestricted. Native Image is the performance target. HotSpot is the correctness target and its timings are included.

The [harness and reproduction instructions](../../serialization/README.md) describe the fixtures, registrations, ownership and timing. The [Java samples](samples.csv) compare both runtimes. The [Node samples](node.csv) come from separate processes. The harness checks exact JDK output after a trusted round trip for all Java peers and checks the V8 fixtures against Node.

The Java serialization wire includes type names, field signatures and a serial version UID. SmallRye and TruffleData build inert graphs. The JDK, Fory and Kryo construct typed objects for the same logical values. Fory and Kryo register types out of band and use different formats. The TruffleData readers keep stream class names inert and never run serialization hooks. The timings exclude the first request for the TruffleData field maps, edits, graph capture and guest projection.

### Build and measurement details

* Local worktree based on `8c667d5e0d02c75a3c5c0a3a6f0bf04ac05237c8`. The new modules and the performance changes were local.
* GraalVM CE 25.7.0-dev+2.1, JDK 25.0.5.1+2-jvmci-25.7-b28. Native Image used O2, compatibility target, Serial GC and no PGO. Both Java runtimes used a 256 MiB maximum heap. Node 26.0.0 used V8 14.6.202.33-node.19.
* Each case includes three process forks, four warmup rounds of at least 60 ms per fork and eight measured rounds of at least 80 ms per fork. A result is retained for each operation. All samples are included.
* SmallRye Serial 1 uses its stream API. Kryo 5.7.1 uses stock field and array serializers. Fory 1.7.8 uses its generated JVM serializer and built-in Native Image object serializer. The ordinary registered configurations passed checks with shared strings and cyclic links. A separate attempt to manually register Fory's annotation-processor output on Native Image failed during serializer construction and is outside this capture.
* The shared Bazel volume had about 2 GiB free. The capture reused the core and V8 publication jars and built the JVM codec with the repository's cached JavaBuilder options, including its annotation processors. The runner used `--built --jvm-jar build/serialization-bytes/verify/libjvm.jar`. The peer jars are SHA-256 pinned in [run.py](../../serialization/run.py). Native Image reported dependency metadata warnings during the build. The resulting executable passed the fixture checks.

| Input | SHA-256 |
| --- | --- |
| core jar | `2f56828e5cf9016169fa9916d1440de22b667a8626c962602cc4b0bfa18444a6` |
| JVM jar | `cc97f02aeca16950c45604aecf1ad355c501dcaab6999abd94d5f4a5ad9ef8e2` |
| V8 jar | `c512367e3cac9fa8d61bf3ccee11bb62fa494f897f711580bb324fa044d0b427` |

## Paired optimization measurements

The [optimization samples](optimization.csv) come from a separate SVM image with three versions of the JVM codec in different packages. The same measurement loop rotated all three engines over the same JDK fixtures. Each version reproduced the JDK bytes before timing. The Unicode case was added later. Initial and intermediate versions were local development snapshots. Their source hashes identify the capture but there are no separate commit IDs for those versions.

* **Initial** built field maps immediately, handled bytes as list entries and wrote through `ByteArrayOutputStream`. Source SHA-256 `28e4cd1b3cea1ddbdd5f0ee318efa85cee839be9a70149ddc5822f81d5f4843f`.
* **Packed** stored primitive bytes contiguously, kept decoded flat fields in descriptor order, checked ASCII words and used a bounded output array. Source SHA-256 `c67ebfce87cd0591c0ebed253a7ed93dcfb120d584132f650bc57f699a06bc3c`.
* **Optimized** also handled standalone byte arrays directly and checked long ASCII encodings in bulk. Source SHA-256 `593cfad4a2badde92bd9acde10c7e40ae67dd34bf01a8c6d0d5e3c800cfe4e39`.

Each cell shows median **nanoseconds / allocated bytes per operation**. The ratio is the median paired initial time divided by optimized time. Parentheses show the smallest and largest fork medians. Bulk ASCII encoding allocates more than the intermediate path while reducing time and allocation compared with the initial path.

| Case | Op | Initial | Packed | Optimized | Initial / optimized |
| --- | --- | ---: | ---: | ---: | ---: |
| text | decode | 1,172 / 912 | 140 / 528 | 143 / 528 | 8.16 (8.07–8.32) |
| text | encode | 5,255 / 1,792 | 1,213 / 712 | 78 / 1,152 | 67.33 (65.66–67.96) |
| bytes | decode | 38,611 / 50,680 | 248 / 4,400 | 145 / 4,224 | 266.02 (264.17–289.75) |
| bytes | encode | 52,314 / 21,216 | 241 / 4,528 | 168 / 4,184 | 308.43 (263.92–317.38) |
| record | decode | 860 / 2,280 | 461 / 864 | 469 / 864 | 1.83 (1.83–1.84) |
| record | encode | 1,879 / 1,576 | 416 / 832 | 412 / 832 | 4.53 (4.48–4.56) |
| cycle | decode | 845 / 2,280 | 457 / 864 | 461 / 864 | 1.82 (1.80–1.84) |
| cycle | encode | 1,918 / 1,584 | 418 / 840 | 427 / 840 | 4.49 (4.45–4.58) |
| batch | decode | 5,652 / 25,720 | 2,661 / 5,136 | 2,661 / 5,136 | 2.11 (2.10–2.14) |
| batch | encode | 11,708 / 12,816 | 3,280 / 4,208 | 3,070 / 4,208 | 3.82 (3.80–3.84) |

## Full peer comparison

The Java and TruffleData V8 columns show median **nanoseconds / allocated bytes per operation**. The bytes column is wire size. Ratios use peer time divided by TruffleData time within each matched window. Above 1 favors TruffleData. Parentheses give the range of fork medians, which can cross 1 for close results.

Node runs independently. Its write timings for records and cycles were unstable. Fifteen of 24 record windows and 21 of 24 cycle windows exceeded 160 ms, with the longest window reaching 1.26 seconds. The table preserves all windows. Treat those numbers as observations from this host only.

### Java object streams on SVM

| Case | Bytes | Op | TruffleData | SmallRye | SmallRye / TD | JDK | JDK / TD |
| --- | ---: | --- | ---: | ---: | ---: | ---: | ---: |
| text | 359 | decode | 145 / 528 | 850 / 1,608 | 5.89 (5.62–5.99) | 504 / 2,744 | 3.47 (3.46–3.48) |
| text | 359 | encode | 82 / 1,152 | 1,913 / 2,384 | 23.20 (22.57–23.61) | 303 / 2,968 | 3.63 (3.60–3.72) |
| unicode | 583 | decode | 1,860 / 2,616 | 1,460 / 3,648 | 0.80 (0.79–0.89) | 766 / 4,448 | 0.42 (0.42–0.45) |
| unicode | 583 | encode | 1,616 / 1,280 | 2,735 / 2,832 | 1.68 (1.63–1.74) | 1,903 / 3,416 | 1.16 (1.08–1.18) |
| bytes | 4123 | decode | 151 / 4,224 | 497 / 8,672 | 3.26 (3.16–3.31) | 1,202 / 7,528 | 7.94 (7.86–8.30) |
| bytes | 4123 | encode | 166 / 4,184 | 595 / 14,024 | 3.59 (3.53–3.64) | 601 / 13,712 | 3.61 (3.55–3.68) |
| record | 143 | decode | 464 / 864 | 1,177 / 2,688 | 2.51 (2.47–2.53) | 2,207 / 4,784 | 4.72 (4.72–4.72) |
| record | 143 | encode | 432 / 832 | 1,130 / 2,560 | 2.61 (2.54–2.78) | 506 / 2,840 | 1.18 (1.13–1.23) |
| cycle | 147 | decode | 484 / 864 | 1,209 / 2,688 | 2.49 (2.47–2.53) | 2,257 / 4,784 | 4.75 (4.70–4.81) |
| cycle | 147 | encode | 455 / 840 | 1,204 / 2,568 | 2.64 (2.61–2.71) | 527 / 2,848 | 1.16 (1.14–1.19) |
| batch | 850 | decode | 2,739 / 5,136 | 5,194 / 15,192 | 1.89 (1.84–1.91) | 8,016 / 11,416 | 2.91 (2.89–2.93) |
| batch | 850 | encode | 3,270 / 4,208 | 5,965 / 9,840 | 1.88 (1.75–1.95) | 5,662 / 7,368 | 1.75 (1.67–1.80) |

### Registered binary codecs on SVM

| Case | Op | TD bytes | TruffleData | Kryo bytes | Kryo | Kryo / TD | Fory bytes | Fory | Fory / TD |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| text | decode | 359 | 145 / 528 | 356 | 228 / 376 | 1.57 (1.56–1.57) | 357 | 54 / 832 | 0.37 (0.37–0.38) |
| text | encode | 359 | 82 / 1,152 | 356 | 726 / 368 | 8.81 (8.47–9.06) | 357 | 383 / 1,080 | 4.70 (4.58–5.06) |
| unicode | decode | 583 | 1,860 / 2,616 | 556 | 721 / 1,040 | 0.40 (0.39–0.41) | 677 | 402 / 1,816 | 0.22 (0.22–0.24) |
| unicode | encode | 583 | 1,616 / 1,280 | 556 | 1,099 / 568 | 0.64 (0.60–0.66) | 677 | 477 / 1,368 | 0.29 (0.28–0.30) |
| bytes | decode | 4123 | 151 / 4,224 | 4100 | 183 / 4,104 | 1.18 (1.17–1.20) | 4101 | 191 / 4,200 | 1.23 (1.20–1.25) |
| bytes | encode | 4123 | 166 / 4,184 | 4100 | 214 / 4,112 | 1.29 (1.28–1.29) | 4101 | 167 / 4,112 | 1.00 (0.99–1.00) |
| record | decode | 143 | 464 / 864 | 9 | 86 / 56 | 0.18 (0.18–0.18) | 12 | 227 / 384 | 0.48 (0.47–0.49) |
| record | encode | 143 | 432 / 832 | 9 | 100 / 24 | 0.23 (0.23–0.25) | 12 | 175 / 200 | 0.40 (0.39–0.42) |
| cycle | decode | 147 | 484 / 864 | 9 | 89 / 56 | 0.19 (0.19–0.19) | 13 | 235 / 384 | 0.48 (0.48–0.49) |
| cycle | encode | 147 | 455 / 840 | 9 | 108 / 24 | 0.24 (0.23–0.25) | 13 | 185 / 200 | 0.41 (0.39–0.42) |
| batch | decode | 850 | 2,739 / 5,136 | 166 | 1,911 / 936 | 0.70 (0.69–0.70) | 235 | 6,085 / 8,240 | 2.23 (2.20–2.26) |
| batch | encode | 850 | 3,270 / 4,208 | 166 | 1,978 / 176 | 0.61 (0.58–0.63) | 235 | 5,222 / 7,448 | 1.66 (1.54–1.72) |

### Java object streams on JVM

| Case | Bytes | Op | TruffleData | SmallRye | SmallRye / TD | JDK | JDK / TD |
| --- | ---: | --- | ---: | ---: | ---: | ---: | ---: |
| text | 359 | decode | 23 / 392 | 255 / 1,592 | 11.07 (10.76–11.34) | 225 / 2,416 | 9.82 (9.52–9.99) |
| text | 359 | encode | 46 / 1,112 | 349 / 2,000 | 7.58 (7.34–7.68) | 190 / 2,480 | 4.16 (2.95–4.23) |
| unicode | 583 | decode | 570 / 2,640 | 518 / 3,640 | 0.89 (0.82–0.92) | 536 / 4,128 | 0.94 (0.83–0.94) |
| unicode | 583 | encode | 390 / 1,328 | 479 / 2,448 | 1.27 (1.16–1.36) | 523 / 2,928 | 1.41 (1.27–1.47) |
| bytes | 4123 | decode | 99 / 4,208 | 308 / 8,696 | 3.12 (3.10–3.13) | 624 / 6,520 | 6.29 (6.25–6.35) |
| bytes | 4123 | encode | 177 / 4,144 | 440 / 14,040 | 2.50 (2.30–2.64) | 520 / 13,856 | 2.96 (2.88–2.98) |
| record | 143 | decode | 187 / 1,136 | 611 / 2,856 | 3.23 (3.22–3.30) | 1,157 / 3,688 | 6.22 (6.20–6.23) |
| record | 143 | encode | 126 / 880 | 357 / 2,512 | 2.83 (2.76–2.93) | 206 / 2,976 | 1.67 (1.60–1.74) |
| cycle | 147 | decode | 185 / 1,136 | 598 / 2,856 | 3.25 (3.18–3.27) | 1,154 / 3,688 | 6.27 (6.10–6.40) |
| cycle | 147 | encode | 130 / 888 | 357 / 2,520 | 2.73 (2.72–2.78) | 215 / 2,984 | 1.66 (1.64–1.67) |
| batch | 850 | decode | 1,442 / 5,960 | 3,218 / 14,960 | 2.24 (2.11–2.27) | 4,215 / 9,920 | 2.94 (2.92–2.99) |
| batch | 850 | encode | 1,298 / 4,520 | 2,519 / 8,104 | 1.86 (1.78–1.98) | 1,520 / 7,568 | 1.17 (1.17–1.18) |

### Registered binary codecs on JVM

| Case | Op | TD bytes | TruffleData | Kryo bytes | Kryo | Kryo / TD | Fory bytes | Fory | Fory / TD |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| text | decode | 359 | 23 / 392 | 356 | 66 / 392 | 2.84 (2.73–2.94) | 357 | 28 / 504 | 1.22 (1.20–1.22) |
| text | encode | 359 | 46 / 1,112 | 356 | 146 / 376 | 3.14 (3.03–3.21) | 357 | 25 / 376 | 0.54 (0.53–0.55) |
| unicode | decode | 583 | 570 / 2,640 | 556 | 319 / 1,064 | 0.55 (0.52–0.55) | 677 | 34 / 824 | 0.06 (0.06–0.06) |
| unicode | encode | 583 | 390 / 1,328 | 556 | 231 / 576 | 0.61 (0.57–0.65) | 677 | 40 / 696 | 0.10 (0.09–0.11) |
| bytes | decode | 4123 | 99 / 4,208 | 4100 | 106 / 4,112 | 1.08 (1.08–1.09) | 4101 | 105 / 4,224 | 1.06 (1.03–1.09) |
| bytes | encode | 4123 | 177 / 4,144 | 4100 | 202 / 4,120 | 1.15 (1.09–1.20) | 4101 | 185 / 4,120 | 1.05 (0.99–1.10) |
| record | decode | 143 | 187 / 1,136 | 9 | 44 / 80 | 0.24 (0.23–0.24) | 12 | 32 / 192 | 0.16 (0.16–0.17) |
| record | encode | 143 | 126 / 880 | 9 | 47 / 32 | 0.38 (0.37–0.39) | 12 | 25 / 32 | 0.19 (0.15–0.23) |
| cycle | decode | 147 | 185 / 1,136 | 9 | 47 / 80 | 0.25 (0.24–0.26) | 13 | 34 / 192 | 0.18 (0.17–0.18) |
| cycle | encode | 147 | 130 / 888 | 9 | 53 / 32 | 0.40 (0.39–0.42) | 13 | 24 / 32 | 0.19 (0.16–0.19) |
| batch | decode | 850 | 1,442 / 5,960 | 166 | 928 / 1,216 | 0.64 (0.64–0.66) | 235 | 378 / 1,632 | 0.26 (0.26–0.27) |
| batch | encode | 850 | 1,298 / 4,520 | 166 | 845 / 184 | 0.63 (0.61–0.66) | 235 | 494 / 2,400 | 0.37 (0.35–0.38) |

### V8 serialization

| Case | Bytes | Op | TruffleData SVM | TruffleData JVM | Node ns |
| --- | ---: | --- | ---: | ---: | ---: |
| text | 357 | decode | 68 / 832 | 15 / 392 | 211 |
| text | 357 | encode | 747 / 1,512 | 100 / 1,536 | 316 |
| bytes | 4102 | decode | 224 / 4,280 | 112 / 4,312 | 360 |
| bytes | 4102 | encode | 334 / 8,640 | 251 / 8,656 | 1,015 |
| record | 31 | decode | 208 / 560 | 84 / 720 | 457 |
| record | 31 | encode | 327 / 736 | 278 / 832 | 8,647 |
| cycle | 39 | decode | 262 / 640 | 103 / 832 | 493 |
| cycle | 39 | encode | 412 / 856 | 370 / 928 | 8,918 |

## Unicode follow-up

The [follow-up samples](unicode.csv) compare the original mixed Unicode reader from the full run with the final reader and the same four peers in one additional six-way experiment. All six read the same logical value as in the full run, using the same timing protocol. The final reader validates modified UTF-8 directly in the input array and decodes into a single character buffer. Its source SHA-256 is `9c6d44bfa3019e1a587b5b1f324649098fdbe74ca90ce15687d4c8c3804a6c77`.

The revised reader was 1.80× faster on Native Image by median paired ratio and reduced allocation from 2,616 to 2,352 bytes. It beat SmallRye in each fork. The JDK, Kryo and Fory remained faster on this Native Image case. On the JVM it beat SmallRye and the JDK, with both registered formats ahead. Absolute timings varied between captures. Compare within this table. The full tables above preserve the earlier measurement and the other cases were not remeasured after this change.

Each cell shows median nanoseconds and allocated bytes per operation. Each ratio divides the named reader's time by the revised reader's time in the same window.

| Runtime | Reader | ns / B | Reader / revised |
| --- | --- | ---: | ---: |
| SVM | Revised | 1,222 / 2,352 | — |
| SVM | Original reader | 2,182 / 2,616 | 1.80 (1.58–1.96) |
| SVM | SmallRye | 2,040 / 3,648 | 1.61 (1.25–1.88) |
| SVM | JDK | 1,116 / 4,448 | 0.89 (0.67–0.97) |
| SVM | Kryo | 944 / 1,040 | 0.77 (0.65–0.82) |
| SVM | Fory | 548 / 1,816 | 0.45 (0.34–0.48) |
| JVM | Revised | 442 / 2,232 | — |
| JVM | Original reader | 839 / 2,640 | 1.72 (1.68–1.76) |
| JVM | SmallRye | 661 / 3,640 | 1.52 (1.45–1.56) |
| JVM | JDK | 709 / 4,496 | 1.58 (1.50–1.66) |
| JVM | Kryo | 430 / 1,064 | 0.91 (0.88–0.98) |
| JVM | Fory | 41 / 824 | 0.09 (0.09–0.10) |

## Correctness and fuzzing status

All 33 focused tests passed on the final code, counting the two codecs, core snapshots, Truffle graph projection and the source policy. The codec suites alone passed 23 tests, including 512 generated valid Java graphs and 512 generated V8 graphs. The optional live oracle checked 1,024 Node-to-Java-to-Node round trips per Node version on 24.22.1, 26.0.0 and 26.15.1. The [testing guide](../../../docs/FUZZING.md#jvm-and-v8-serialization) distinguishes these deterministic checks from continuous coverage-guided fuzzing, which neither codec has yet.

JaCoCo 0.8.16 measured the production codec packages on JDK 25, including nested classes. The figures exclude the core and Truffle modules, the live Node oracle and Native Image.

| Codec | Lines | Branches | Methods |
| --- | ---: | ---: | ---: |
| JVM | 545/557 (97.8%) | 430/486 (88.5%) | 76/79 (96.2%) |
| V8 | 431/456 (94.5%) | 283/323 (87.6%) | 70/79 (88.6%) |
