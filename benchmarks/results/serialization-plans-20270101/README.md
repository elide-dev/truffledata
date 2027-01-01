# Build-time serialization plans, January 1, 2027

The [Java follow-up](../serialization-kryo-20270101/README.md) measures the subsequent string and flat-graph optimizations. The V8 results below remain current.

## Native Image

Reusing the Java row descriptor cut median decode time from **472 to 117 ns** and allocation from **872 to 296 bytes**. The same Java object stream still carries its full class and field metadata. The plan avoids rebuilding it for matching layouts. The 32-row batch already shares one row descriptor across all rows, so its improvement was smaller.

| Matched workload | Decode speedup | Encode speedup | Decode allocation, ordinary → plan | Encode allocation, ordinary → plan |
| --- | ---: | ---: | ---: | ---: |
| Java row | 3.99× | 3.32× | 872 → 296 B | 840 → 800 B |
| Java cycle | 3.83× | 3.05× | 872 → 296 B | 848 → 808 B |
| Java batch of 32 | 1.25× | 1.17× | 5,144 → 4,440 B | 4,216 → 4,136 B |
| V8 object | 1.48× | 1.59× | 568 → 424 B | 760 → 512 B |
| V8 cycle | 1.54× | 1.66× | 648 → 456 B | 880 → 592 B |

* **Same wire.** Planned Java serialization led SmallRye on all 12 operations and the JDK on 11. The JDK read the Unicode string faster.
* **Registered formats.** On all six Java row, cycle and batch operations, the plan beat Fory and trailed Kryo. A row takes 143 bytes on the Java wire, 9 with Kryo and 12 with Fory. TruffleData led both on ASCII writes and 4 KiB byte-array reads. The byte-array write comparison with Fory varied across processes.
* **Controls.** The string and byte cases have no matching row descriptors or V8 properties. Their paired plan ratios were within about 1% of the ordinary codecs, with unchanged allocation.

## JVM

Planned Java row reads improved 3.60× and writes 1.79×. Kryo and Fory led on all six Java row, cycle and batch operations. The V8 cycle read had a 1.07× median ratio with a range of 0.91–1.68 across processes. JVM byte-array reads regressed by about 2%.

## Measurement details

The [benchmark guide](../../serialization/README.md) describes the inputs, peer configuration and reproduction steps. [Raw Java samples](samples.csv) cover both Native Image and HotSpot. The [initialization report excerpt](initialization.csv) records the generated features that initialized both holders, both metadata contracts and the two plan implementations during image construction. The benchmark did not enable package-wide build-time initialization for TruffleData.

* Local working tree based on `8c667d5e0d02c75a3c5c0a3a6f0bf04ac05237c8`. Shared Apple M5 Max running macOS 26.6.2 with unrestricted affinity. No remote workers or PGO.
* GraalVM CE 25.7.0-dev+2.1 with JDK 25.0.5.1+2-jvmci-25.7-b28. Native Image used O2, compatibility architecture and Serial GC. Both Java runtimes had a 256 MiB heap limit. Native Image emitted dependency serialization metadata warnings. The JVM and native executables passed fixture checks before timing.
* Each runtime used three fresh processes. Every case had four warmup windows of at least 60 ms and eight measured windows of at least 80 ms per process. Engines rotated through the first position. All 4,224 Java windows and 192 Node windows are included.
* Each timing cell for a Java engine gives median **ns/op / allocated bytes/op**. Each ratio is the median of 24 paired ratios for the same case, operation, fork and round. Values above 1 favor the plan. Parentheses show the range of the three process medians. These ranges do not estimate confidence intervals.
* The generated [JVM contract](../../plans/JvmContract.java) describes the row and row array. The [V8 contract](../../plans/V8Contract.java) covers the property order shared by the ordinary and cyclic objects. Both use default budgets. Each encoder receives the graph produced by its own decoder. Both TruffleData encoders also reproduced the input bytes from the other decoder's graph before timing. Field map materialization, edits, guest interop and plan construction are outside the measured operations.
* SmallRye Serial 1 reads the same Java wire into inert values. The JDK binds live classes. Kryo 5.7.1 and Apache Fory 1.7.8 use registration, reference tracking and their own binary formats. Fory used its built-in object serializer on Native Image and generated code on the JVM. Sizes in the registered-codec tables show how much less data those codecs process on small objects.
* [Node samples](node.csv) use Node 26.0.0 in separate processes. Object and cycle writes had large stalls. Some 80 ms windows ran for over 1.5 seconds. Treat Node times as context only.
* The [earlier baseline](../serialization-20270101/README.md) is preserved separately. Use the ordinary and planned paths in this capture for the paired comparison.

### Build inputs

All seven jars came from the same local Bazel build. The shared cache had little free space, so the build used an isolated case-sensitive output base. The benchmark ran with `--built --bazel-bin build/serialization-plans/bazel-bin`. The runner pins [peer artifact hashes](../../serialization/run.py).

| Jar | SHA-256 |
| --- | --- |
| `truffledata-core-1.2.0-SNAPSHOT.jar` | `2f56828e5cf9016169fa9916d1440de22b667a8626c962602cc4b0bfa18444a6` |
| `truffledata-jvm-1.2.0-SNAPSHOT.jar` | `8271fe696a0b276c4adea377990fa15c85f62b0ec95d3efd6893ff57e472d0c0` |
| `truffledata-v8-1.2.0-SNAPSHOT.jar` | `32b0b9c2a04c6ff7ef418b83e9ed3b75a840fbdd55fcd80eb2b8dd20508af706` |
| `libjvm.jar` | `97720c72c93c881297663defb97ddc9bc024e0b769afa72e6045e0ca41edc4ce` |
| `libv8.jar` | `c38cd7e1c5a3f7c75ae39bcae8526d9ce974e8223bd8a599644e8b2753eddddb` |
| `libjvm_contract.jar` | `851632d6f827905b5a25f097b0c61f9131ae4876434be7827a78aade0cb5f829` |
| `libv8_contract.jar` | `b5c8908876e58ae3533bc563b91ad31b31cb54a417caa6853ff0d1152a043532` |

## Full results

Run the following command at the repository root to regenerate the tables from the archived CSV files.

```sh
python3 benchmarks/serialization/run.py --summary benchmarks/results/serialization-plans-20270101
```

### Build-time plans on SVM

| Format | Case | Bytes | Op | Runtime ns / B | Plan ns / B | Runtime / Plan |
| --- | --- | ---: | --- | ---: | ---: | ---: |
| java | text | 359 | decode | 170 / 536 | 168 / 536 | 1.00 (1.00–1.15) |
| java | text | 359 | encode | 86 / 1,152 | 86 / 1,152 | 1.00 (0.94–1.01) |
| java | unicode | 583 | decode | 1,128 / 2,360 | 1,157 / 2,360 | 0.99 (0.95–1.00) |
| java | unicode | 583 | encode | 1,506 / 1,288 | 1,508 / 1,288 | 1.00 (1.00–1.04) |
| java | bytes | 4123 | decode | 150 / 4,224 | 149 / 4,224 | 1.00 (1.00–1.00) |
| java | bytes | 4123 | encode | 174 / 4,184 | 168 / 4,184 | 1.00 (1.00–1.04) |
| java | record | 143 | decode | 472 / 872 | 117 / 296 | 3.99 (3.99–4.04) |
| java | record | 143 | encode | 418 / 840 | 126 / 800 | 3.32 (3.29–3.42) |
| java | cycle | 147 | decode | 533 / 872 | 140 / 296 | 3.83 (3.82–3.83) |
| java | cycle | 147 | encode | 441 / 848 | 141 / 808 | 3.05 (3.03–3.23) |
| java | batch | 850 | decode | 2,904 / 5,144 | 2,390 / 4,440 | 1.25 (1.19–1.29) |
| java | batch | 850 | encode | 3,394 / 4,216 | 2,888 / 4,136 | 1.17 (1.13–1.27) |
| v8 | text | 357 | decode | 69 / 840 | 69 / 840 | 1.00 (0.98–1.04) |
| v8 | text | 357 | encode | 742 / 1,520 | 743 / 1,520 | 0.99 (0.98–1.04) |
| v8 | bytes | 4102 | decode | 247 / 4,288 | 248 / 4,288 | 0.99 (0.99–1.01) |
| v8 | bytes | 4102 | encode | 337 / 8,648 | 335 / 8,648 | 1.00 (0.99–1.01) |
| v8 | record | 31 | decode | 208 / 568 | 141 / 424 | 1.48 (1.47–1.51) |
| v8 | record | 31 | encode | 327 / 760 | 207 / 512 | 1.59 (1.52–1.62) |
| v8 | cycle | 39 | decode | 261 / 648 | 168 / 456 | 1.54 (1.52–1.60) |
| v8 | cycle | 39 | encode | 399 / 880 | 247 / 592 | 1.66 (1.63–1.81) |

### Java object streams on SVM

| Case | Bytes | Op | Plan | SmallRye | SmallRye / Plan | JDK | JDK / Plan |
| --- | ---: | --- | ---: | ---: | ---: | ---: | ---: |
| text | 359 | decode | 168 / 536 | 946 / 1,608 | 5.90 (5.52–6.62) | 585 / 2,744 | 3.65 (3.45–5.05) |
| text | 359 | encode | 86 / 1,152 | 1,897 / 2,384 | 22.13 (20.04–22.18) | 299 / 2,968 | 3.41 (3.33–3.44) |
| unicode | 583 | decode | 1,157 / 2,360 | 1,626 / 3,648 | 1.35 (1.33–1.44) | 870 / 4,448 | 0.73 (0.70–0.86) |
| unicode | 583 | encode | 1,508 / 1,288 | 2,489 / 2,832 | 1.64 (1.63–1.66) | 1,772 / 3,416 | 1.17 (1.15–1.19) |
| bytes | 4123 | decode | 149 / 4,224 | 477 / 8,672 | 3.19 (3.15–3.21) | 1,234 / 7,528 | 8.27 (8.22–8.34) |
| bytes | 4123 | encode | 168 / 4,184 | 624 / 14,024 | 3.61 (3.42–3.70) | 612 / 13,712 | 3.64 (3.18–3.66) |
| record | 143 | decode | 117 / 296 | 1,157 / 2,688 | 9.82 (9.80–9.94) | 2,179 / 4,768 | 18.56 (18.40–18.56) |
| record | 143 | encode | 126 / 800 | 1,162 / 2,560 | 9.14 (8.48–9.35) | 514 / 2,840 | 4.07 (3.72–4.11) |
| cycle | 147 | decode | 140 / 296 | 1,288 / 2,688 | 9.46 (8.96–9.81) | 2,402 / 4,768 | 17.55 (17.38–18.05) |
| cycle | 147 | encode | 141 / 808 | 1,228 / 2,568 | 8.65 (8.37–8.94) | 529 / 2,848 | 3.80 (3.57–3.90) |
| batch | 850 | decode | 2,390 / 4,440 | 5,947 / 15,192 | 2.48 (2.45–2.53) | 8,787 / 11,400 | 3.72 (3.71–3.73) |
| batch | 850 | encode | 2,888 / 4,136 | 6,105 / 9,840 | 2.20 (2.07–2.22) | 5,638 / 7,368 | 1.99 (1.83–2.02) |

### Registered binary codecs on SVM

| Case | Op | Plan bytes | Plan | Kryo bytes | Kryo | Kryo / Plan | Fory bytes | Fory | Fory / Plan |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| text | decode | 359 | 168 / 536 | 356 | 247 / 376 | 1.58 (1.47–2.88) | 357 | 62 / 832 | 0.37 (0.37–0.62) |
| text | encode | 359 | 86 / 1,152 | 356 | 681 / 368 | 8.00 (7.78–8.32) | 357 | 378 / 1,080 | 4.46 (4.42–4.83) |
| unicode | decode | 583 | 1,157 / 2,360 | 556 | 783 / 1,040 | 0.68 (0.66–0.78) | 677 | 432 / 1,816 | 0.37 (0.36–0.40) |
| unicode | encode | 583 | 1,508 / 1,288 | 556 | 1,021 / 568 | 0.67 (0.66–0.69) | 677 | 434 / 1,368 | 0.29 (0.28–0.30) |
| bytes | decode | 4123 | 149 / 4,224 | 4100 | 175 / 4,104 | 1.17 (1.14–1.17) | 4101 | 183 / 4,200 | 1.23 (1.22–1.24) |
| bytes | encode | 4123 | 168 / 4,184 | 4100 | 227 / 4,112 | 1.30 (1.24–1.37) | 4101 | 181 / 4,112 | 1.06 (0.91–1.09) |
| record | decode | 143 | 117 / 296 | 9 | 86 / 56 | 0.73 (0.73–0.74) | 12 | 222 / 384 | 1.89 (1.88–1.92) |
| record | encode | 143 | 126 / 800 | 9 | 101 / 24 | 0.80 (0.73–0.82) | 12 | 179 / 200 | 1.43 (1.42–1.43) |
| cycle | decode | 147 | 140 / 296 | 9 | 95 / 56 | 0.70 (0.70–0.71) | 13 | 241 / 384 | 1.84 (1.79–1.90) |
| cycle | encode | 147 | 141 / 808 | 9 | 110 / 24 | 0.77 (0.73–0.80) | 13 | 188 / 200 | 1.33 (1.31–1.42) |
| batch | decode | 850 | 2,390 / 4,440 | 166 | 2,036 / 936 | 0.85 (0.84–0.89) | 235 | 6,529 / 8,240 | 2.75 (2.74–2.81) |
| batch | encode | 850 | 2,888 / 4,136 | 166 | 2,027 / 176 | 0.71 (0.66–0.76) | 235 | 5,318 / 7,448 | 1.86 (1.80–1.96) |

### Build-time plans on JVM

| Format | Case | Bytes | Op | Runtime ns / B | Plan ns / B | Runtime / Plan |
| --- | --- | ---: | --- | ---: | ---: | ---: |
| java | text | 359 | decode | 23 / 392 | 23 / 392 | 1.01 (1.00–1.01) |
| java | text | 359 | encode | 46 / 1,112 | 47 / 1,112 | 0.99 (0.98–1.00) |
| java | unicode | 583 | decode | 351 / 2,416 | 364 / 2,416 | 1.00 (1.00–1.04) |
| java | unicode | 583 | encode | 403 / 1,104 | 398 / 1,104 | 1.01 (1.01–1.04) |
| java | bytes | 4123 | decode | 96 / 4,208 | 99 / 4,208 | 0.98 (0.97–0.99) |
| java | bytes | 4123 | encode | 185 / 4,144 | 185 / 4,144 | 1.02 (0.98–1.03) |
| java | record | 143 | decode | 193 / 1,128 | 54 / 352 | 3.60 (3.42–3.65) |
| java | record | 143 | encode | 124 / 888 | 72 / 888 | 1.79 (1.69–1.82) |
| java | cycle | 147 | decode | 191 / 1,128 | 56 / 352 | 3.45 (3.32–3.56) |
| java | cycle | 147 | encode | 142 / 920 | 76 / 896 | 1.91 (1.85–1.91) |
| java | batch | 850 | decode | 1,443 / 6,024 | 1,252 / 5,064 | 1.15 (1.15–1.16) |
| java | batch | 850 | encode | 1,563 / 4,576 | 1,468 / 4,528 | 1.06 (1.06–1.06) |
| v8 | text | 357 | decode | 16 / 392 | 16 / 392 | 1.00 (1.00–1.04) |
| v8 | text | 357 | encode | 104 / 1,536 | 105 / 1,536 | 0.98 (0.95–1.00) |
| v8 | bytes | 4102 | decode | 111 / 4,312 | 109 / 4,312 | 1.00 (1.00–1.05) |
| v8 | bytes | 4102 | encode | 272 / 8,560 | 250 / 8,560 | 1.00 (0.79–1.27) |
| v8 | record | 31 | decode | 91 / 720 | 66 / 504 | 1.25 (1.15–1.82) |
| v8 | record | 31 | encode | 293 / 800 | 198 / 488 | 1.48 (1.39–1.48) |
| v8 | cycle | 39 | decode | 114 / 832 | 105 / 544 | 1.07 (0.91–1.68) |
| v8 | cycle | 39 | encode | 366 / 944 | 245 / 576 | 1.47 (1.46–1.55) |

### Java object streams on JVM

| Case | Bytes | Op | Plan | SmallRye | SmallRye / Plan | JDK | JDK / Plan |
| --- | ---: | --- | ---: | ---: | ---: | ---: | ---: |
| text | 359 | decode | 23 / 392 | 255 / 1,592 | 11.30 (11.26–11.33) | 226 / 2,416 | 9.98 (9.96–9.99) |
| text | 359 | encode | 47 / 1,112 | 356 / 2,000 | 7.61 (7.55–7.74) | 194 / 2,480 | 4.08 (3.08–4.21) |
| unicode | 583 | decode | 364 / 2,416 | 553 / 3,640 | 1.47 (1.46–1.53) | 526 / 4,128 | 1.52 (1.40–1.53) |
| unicode | 583 | encode | 398 / 1,104 | 463 / 2,448 | 1.17 (1.14–1.18) | 521 / 3,096 | 1.30 (1.26–1.33) |
| bytes | 4123 | decode | 99 / 4,208 | 310 / 8,696 | 3.10 (2.76–3.20) | 626 / 6,520 | 6.36 (5.51–6.46) |
| bytes | 4123 | encode | 185 / 4,144 | 426 / 14,040 | 2.32 (2.26–2.34) | 496 / 13,856 | 2.73 (2.64–2.96) |
| record | 143 | decode | 54 / 352 | 594 / 2,856 | 10.98 (10.94–11.19) | 1,143 / 3,688 | 21.17 (20.80–21.62) |
| record | 143 | encode | 72 / 888 | 343 / 2,512 | 5.02 (4.70–5.09) | 215 / 2,976 | 3.05 (2.85–3.20) |
| cycle | 147 | decode | 56 / 352 | 607 / 2,856 | 10.82 (10.27–11.00) | 1,147 / 3,688 | 20.32 (20.29–20.81) |
| cycle | 147 | encode | 76 / 896 | 362 / 2,520 | 4.82 (4.72–4.87) | 223 / 2,984 | 2.85 (2.78–3.03) |
| batch | 850 | decode | 1,252 / 5,064 | 3,238 / 14,960 | 2.61 (2.57–2.69) | 4,261 / 9,920 | 3.41 (3.37–3.57) |
| batch | 850 | encode | 1,468 / 4,528 | 2,541 / 8,104 | 1.69 (1.62–1.75) | 1,654 / 7,568 | 1.13 (1.12–1.21) |

### Registered binary codecs on JVM

| Case | Op | Plan bytes | Plan | Kryo bytes | Kryo | Kryo / Plan | Fory bytes | Fory | Fory / Plan |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| text | decode | 359 | 23 / 392 | 356 | 65 / 392 | 2.91 (2.75–2.94) | 357 | 28 / 504 | 1.24 (1.24–1.24) |
| text | encode | 359 | 47 / 1,112 | 356 | 144 / 376 | 3.09 (3.07–3.10) | 357 | 25 / 376 | 0.53 (0.52–0.57) |
| unicode | decode | 583 | 364 / 2,416 | 556 | 376 / 1,064 | 0.93 (0.88–1.10) | 677 | 34 / 824 | 0.09 (0.09–0.10) |
| unicode | encode | 583 | 398 / 1,104 | 556 | 227 / 576 | 0.57 (0.57–0.61) | 677 | 37 / 696 | 0.09 (0.09–0.10) |
| bytes | decode | 4123 | 99 / 4,208 | 4100 | 113 / 4,112 | 1.09 (0.97–1.79) | 4101 | 107 / 4,224 | 1.07 (0.93–1.24) |
| bytes | encode | 4123 | 185 / 4,144 | 4100 | 196 / 4,120 | 1.07 (1.04–1.07) | 4101 | 183 / 4,120 | 0.99 (0.96–1.02) |
| record | decode | 143 | 54 / 352 | 9 | 45 / 80 | 0.83 (0.82–0.84) | 12 | 31 / 192 | 0.57 (0.56–0.59) |
| record | encode | 143 | 72 / 888 | 9 | 47 / 32 | 0.68 (0.64–0.70) | 12 | 20 / 32 | 0.28 (0.27–0.32) |
| cycle | decode | 147 | 56 / 352 | 9 | 48 / 80 | 0.82 (0.80–0.88) | 13 | 33 / 192 | 0.59 (0.59–0.60) |
| cycle | encode | 147 | 76 / 896 | 9 | 53 / 32 | 0.68 (0.66–0.73) | 13 | 22 / 32 | 0.29 (0.28–0.30) |
| batch | decode | 850 | 1,252 / 5,064 | 166 | 910 / 1,216 | 0.73 (0.71–0.75) | 235 | 384 / 1,632 | 0.31 (0.29–0.32) |
| batch | encode | 850 | 1,468 / 4,528 | 166 | 850 / 184 | 0.58 (0.57–0.62) | 235 | 477 / 2,400 | 0.33 (0.31–0.33) |

### V8 serialization

| Case | Bytes | Op | Plan SVM | Plan JVM | Node ns |
| --- | ---: | --- | ---: | ---: | ---: |
| text | 357 | decode | 69 / 840 | 16 / 392 | 207 |
| text | 357 | encode | 743 / 1,520 | 105 / 1,536 | 315 |
| bytes | 4102 | decode | 248 / 4,288 | 109 / 4,312 | 354 |
| bytes | 4102 | encode | 335 / 8,648 | 250 / 8,560 | 1,052 |
| record | 31 | decode | 141 / 424 | 66 / 504 | 436 |
| record | 31 | encode | 207 / 512 | 198 / 488 | 8,608 |
| cycle | 39 | decode | 168 / 456 | 105 / 544 | 479 |
| cycle | 39 | encode | 247 / 592 | 245 / 576 | 8,744 |
