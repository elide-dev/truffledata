# Java serialization versus Kryo, January 1, 2027

**TruffleData led Kryo on all 12 measured Native Image operations.** All three process medians favored the plan on each operation. The [first plan implementation](../serialization-plans-20270101/README.md) had trailed Kryo on eight cases, covering Unicode, rows, cycles and batches in both directions. The new string path also benefits callers without a plan. Rows and batches use the matching [build-time descriptor plan](../../../docs/STATIC_PLANS.md#jvm-and-v8-serialization).

| Native Image | Plan read | Kryo read | Kryo / plan | Plan write | Kryo write | Kryo / plan |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| ASCII | 44 ns | 249 ns | 5.80× | 69 ns | 724 ns | 10.75× |
| Unicode | 547 ns | 802 ns | 1.44× | 676 ns | 1,055 ns | 1.49× |
| 4 KiB bytes | 153 ns | 177 ns | 1.17× | 169 ns | 236 ns | 1.35× |
| Row | 66 ns | 89 ns | 1.37× | 69 ns | 105 ns | 1.53× |
| Cycle | 68 ns | 93 ns | 1.35× | 75 ns | 108 ns | 1.40× |
| 32 rows | 980 ns | 2,014 ns | 1.98× | 1,100 ns | 2,111 ns | 1.83× |

The ratios use paired windows, so dividing the rounded times in this table can give a different answer. The narrowest lead came on 4 KiB byte-array reads. The paired ratios for those reads ranged from 1.16× to 1.22× across processes.

* SmallRye Serial and the JDK trailed on all 12 Native Image operations. Fory led on both Unicode operations. Fory and TruffleData were close on byte-array writes and the order varied between processes.
* Kryo retained an advantage in wire size and allocations. For example, the Java row carries 143 bytes on the wire compared with 9 for registered Kryo. Reading it allocated 152 bytes with the plan and 56 with Kryo. Writing it allocated 384 and 24 bytes respectively.
* These measurements cover the six specified fixtures. The row and batch results depend on the matching layout and encoding the decoded values before requesting editable maps. The latency improvements do not imply the same ratios for other object graphs.

## HotSpot

The plan led Kryo on 10 of 12 paired comparisons. Unicode reads were close, with per-process ratios from 0.97 to 1.02. Kryo wrote Unicode faster at 252 ns versus 431 ns. The plan led the JDK and SmallRye across all twelve operations. Fory led on seven, including Unicode, row and cycle writes and both batch operations.

## Scope

This capture uses the [serialization harness](../../serialization/README.md) on a shared Apple M5 Max with macOS 26.6.2. The local tree was based on `8c667d5e0d02c75a3c5c0a3a6f0bf04ac05237c8`. The [earlier build-time plan comparison](../serialization-plans-20270101/README.md) covers the preceding implementation and the V8 results. Only the Java object-stream codec changed in this follow-up.

### What changed

* The common reader and writer handle a root string directly. The modified UTF-8 reader validates canonical encodings and reads the two trailing bytes of a three-byte unit together. The writer counts the encoded bytes from UTF-16 units, then writes the full stream into an exact-size array. Java's NUL, unpaired surrogate and long-string encodings are preserved.
* A generated plan recognizes a complete flat class descriptor, including its serial version UID, field signatures and handle layout. Small, homogeneous row graphs can use a bounded array of handles. Each call checks the plan's structural and byte limits. A different layout, reference pattern or an exposed editable field map can select the general codec. Each call constructs a new graph or returns an owned output array. No result is cached.
* The [initialization excerpt](initialization.csv) verifies that Native Image initialized the plan holders and their metadata at build time. The Java codec never loads a class named by the stream or runs deserialization hooks.

### Measurement

The [raw samples](kryo-probe.csv) include 3,456 windows across three independent processes per runtime. Each operation warmed up for four windows of at least 60 ms per process, then ran for eight measured windows of at least 80 ms. The six engines rotated first position. Timings exclude startup, plan construction, fixture creation, field map access, graph capture and guest projection. The plan writes a graph read by the plan. The ordinary codec writes a graph read by the ordinary codec. Both encoders also had to reproduce the JDK input from the other decoder's graph before timing.

The tables give median nanoseconds per operation and allocated bytes per operation across 24 windows per case. Ratios are the median of the 24 paired peer times divided by plan times. Above 1 favors the plan. Parentheses show the range of per-process median ratios. These are local observations with no confidence interval.

Native Image used GraalVM CE 25.7.0-dev+2.1, JDK 25.0.5.1+2-jvmci-25.7-b28, O2, the compatibility architecture, Serial GC and no PGO. HotSpot used its default GC. Both runtimes had a 256 MiB maximum heap. The build emitted warnings about serialization metadata in dependencies. JVM and Native Image preflight checks passed. Local disk space ran low. The private Bazel server shut down during the first HotSpot process and the temporary build volume was released early in the second Native Image process. The remaining HotSpot processes used byte-identical copies of the same jars. All windows are retained.

Kryo 5.7.1 used registered, reference-tracking stock serializers, thread-confined input and output buffers and an owned output copy. Apache Fory 1.7.8 used its registered Java mode with reference tracking, its built-in object serializer on Native Image and generated code on HotSpot. Both have compact formats with out-of-band registration and produce typed objects. SmallRye Serial 1 reads the Java stream into inert values. The JDK reads the same stream into live classes. All peers use trusted fixtures and the [same settings and checks](../../serialization/README.md#what-the-java-comparisons-measure) as the preceding comparison.

### Reproduce

Run these commands from the repository root with the project's GraalVM in `JAVA_HOME`. The second command regenerates the tables from the archived data alone.

```sh
python3 benchmarks/serialization/run.py --probe 3 --probe-peers td,smallrye,jdk,kryo,fory --probe-jvm
python3 benchmarks/serialization/run.py --summary benchmarks/results/serialization-kryo-20270101 \
  --probe 3 --probe-peers td,smallrye,jdk,kryo,fory --probe-jvm
```

The capture used `--built --bazel-bin build/serialization-plans/bazel-bin` with a local Bazel build in a temporary case-sensitive output base. [run.py](../../serialization/run.py) pins peer hashes. The TruffleData jar inputs were as follows.

| Jar | SHA-256 |
| --- | --- |
| `truffledata-core-1.2.0-SNAPSHOT.jar` | `2f56828e5cf9016169fa9916d1440de22b667a8626c962602cc4b0bfa18444a6` |
| `truffledata-jvm-1.2.0-SNAPSHOT.jar` | `5f8b1f06ac2183871577c001b28a56873bae2711603511a07dc73f88c1ec8b82` |
| `truffledata-v8-1.2.0-SNAPSHOT.jar` | `32b0b9c2a04c6ff7ef418b83e9ed3b75a840fbdd55fcd80eb2b8dd20508af706` |
| `libjvm.jar` | `97720c72c93c881297663defb97ddc9bc024e0b769afa72e6045e0ca41edc4ce` |
| `libv8.jar` | `c38cd7e1c5a3f7c75ae39bcae8526d9ce974e8223bd8a599644e8b2753eddddb` |
| `libjvm_contract.jar` | `851632d6f827905b5a25f097b0c61f9131ae4876434be7827a78aade0cb5f829` |
| `libv8_contract.jar` | `b5c8908876e58ae3533bc563b91ad31b31cb54a417caa6853ff0d1152a043532` |

## Full results

### Java probe on SVM (3 fork(s))

| Case | Op | Plan bytes | Plan ns / B | Peer | Peer bytes | Peer ns / B | Peer / Plan |
| --- | --- | ---: | ---: | --- | ---: | ---: | ---: |
| text | decode | 359 | 44 / 376 | td | 359 | 43 / 376 | 1.00 (0.99–1.02) |
| text | decode | 359 | 44 / 376 | smallrye | 359 | 938 / 1,608 | 21.49 (21.11–22.00) |
| text | decode | 359 | 44 / 376 | jdk | 359 | 572 / 2,744 | 13.22 (12.58–13.93) |
| text | decode | 359 | 44 / 376 | kryo | 356 | 249 / 376 | 5.80 (5.65–6.09) |
| text | decode | 359 | 44 / 376 | fory | 357 | 60 / 832 | 1.36 (1.34–1.42) |
| text | encode | 359 | 69 / 1,104 | td | 359 | 69 / 1,104 | 0.99 (0.97–1.02) |
| text | encode | 359 | 69 / 1,104 | smallrye | 359 | 2,060 / 2,384 | 29.39 (28.76–30.80) |
| text | encode | 359 | 69 / 1,104 | jdk | 359 | 312 / 2,968 | 4.50 (4.40–5.09) |
| text | encode | 359 | 69 / 1,104 | kryo | 356 | 724 / 368 | 10.75 (10.18–12.17) |
| text | encode | 359 | 69 / 1,104 | fory | 357 | 412 / 1,080 | 5.84 (5.69–6.32) |
| unicode | decode | 583 | 547 / 2,200 | td | 583 | 555 / 2,200 | 1.00 (1.00–1.02) |
| unicode | decode | 583 | 547 / 2,200 | smallrye | 583 | 1,514 / 3,648 | 2.84 (2.81–2.88) |
| unicode | decode | 583 | 547 / 2,200 | jdk | 583 | 918 / 4,448 | 1.50 (1.48–1.51) |
| unicode | decode | 583 | 547 / 2,200 | kryo | 556 | 802 / 1,040 | 1.44 (1.42–1.47) |
| unicode | decode | 583 | 547 / 2,200 | fory | 677 | 429 / 1,816 | 0.78 (0.77–0.81) |
| unicode | encode | 583 | 676 / 1,272 | td | 583 | 688 / 1,272 | 1.00 (0.99–1.01) |
| unicode | encode | 583 | 676 / 1,272 | smallrye | 583 | 2,604 / 2,832 | 3.80 (3.69–3.81) |
| unicode | encode | 583 | 676 / 1,272 | jdk | 583 | 1,899 / 3,416 | 2.73 (2.53–2.80) |
| unicode | encode | 583 | 676 / 1,272 | kryo | 556 | 1,055 / 568 | 1.49 (1.37–1.55) |
| unicode | encode | 583 | 676 / 1,272 | fory | 677 | 436 / 1,368 | 0.65 (0.63–0.66) |
| bytes | decode | 4123 | 153 / 4,224 | td | 4123 | 153 / 4,224 | 1.00 (0.99–1.00) |
| bytes | decode | 4123 | 153 / 4,224 | smallrye | 4123 | 482 / 8,672 | 3.17 (3.13–3.21) |
| bytes | decode | 4123 | 153 / 4,224 | jdk | 4123 | 1,213 / 7,528 | 7.98 (7.85–8.37) |
| bytes | decode | 4123 | 153 / 4,224 | kryo | 4100 | 177 / 4,104 | 1.17 (1.16–1.22) |
| bytes | decode | 4123 | 153 / 4,224 | fory | 4101 | 190 / 4,200 | 1.22 (1.21–1.24) |
| bytes | encode | 4123 | 169 / 4,184 | td | 4123 | 166 / 4,184 | 0.99 (0.99–1.00) |
| bytes | encode | 4123 | 169 / 4,184 | smallrye | 4123 | 625 / 14,024 | 3.60 (3.57–3.69) |
| bytes | encode | 4123 | 169 / 4,184 | jdk | 4123 | 612 / 13,712 | 3.53 (3.51–3.54) |
| bytes | encode | 4123 | 169 / 4,184 | kryo | 4100 | 236 / 4,112 | 1.35 (1.29–1.37) |
| bytes | encode | 4123 | 169 / 4,184 | fory | 4101 | 175 / 4,112 | 0.99 (0.98–1.02) |
| record | decode | 143 | 66 / 152 | td | 143 | 451 / 816 | 6.64 (6.55–6.72) |
| record | decode | 143 | 66 / 152 | smallrye | 143 | 1,215 / 2,688 | 18.30 (18.17–18.87) |
| record | decode | 143 | 66 / 152 | jdk | 143 | 2,313 / 4,768 | 34.04 (33.35–35.37) |
| record | decode | 143 | 66 / 152 | kryo | 9 | 89 / 56 | 1.37 (1.36–1.42) |
| record | decode | 143 | 66 / 152 | fory | 12 | 235 / 384 | 3.53 (3.46–3.54) |
| record | encode | 143 | 69 / 384 | td | 143 | 431 / 840 | 6.13 (6.06–6.39) |
| record | encode | 143 | 69 / 384 | smallrye | 143 | 1,227 / 2,560 | 17.01 (16.92–17.56) |
| record | encode | 143 | 69 / 384 | jdk | 143 | 520 / 2,840 | 7.52 (7.42–7.66) |
| record | encode | 143 | 69 / 384 | kryo | 9 | 105 / 24 | 1.53 (1.48–1.56) |
| record | encode | 143 | 69 / 384 | fory | 12 | 181 / 200 | 2.60 (2.55–2.69) |
| cycle | decode | 147 | 68 / 152 | td | 147 | 465 / 816 | 6.61 (6.55–6.77) |
| cycle | decode | 147 | 68 / 152 | smallrye | 147 | 1,226 / 2,688 | 18.09 (18.00–18.20) |
| cycle | decode | 147 | 68 / 152 | jdk | 147 | 2,282 / 4,768 | 33.55 (33.01–33.83) |
| cycle | decode | 147 | 68 / 152 | kryo | 9 | 93 / 56 | 1.35 (1.30–1.39) |
| cycle | decode | 147 | 68 / 152 | fory | 13 | 243 / 384 | 3.53 (3.45–3.60) |
| cycle | encode | 147 | 75 / 392 | td | 147 | 430 / 848 | 5.73 (5.59–5.90) |
| cycle | encode | 147 | 75 / 392 | smallrye | 147 | 1,192 / 2,568 | 15.86 (15.74–16.14) |
| cycle | encode | 147 | 75 / 392 | jdk | 147 | 520 / 2,848 | 6.88 (6.77–7.12) |
| cycle | encode | 147 | 75 / 392 | kryo | 9 | 108 / 24 | 1.40 (1.37–1.49) |
| cycle | encode | 147 | 75 / 392 | fory | 13 | 186 / 200 | 2.45 (2.37–2.52) |
| batch | decode | 850 | 980 / 2,408 | td | 850 | 2,723 / 3,352 | 2.75 (2.75–2.81) |
| batch | decode | 850 | 980 / 2,408 | smallrye | 850 | 5,332 / 15,192 | 5.42 (5.30–5.80) |
| batch | decode | 850 | 980 / 2,408 | jdk | 850 | 8,108 / 11,400 | 8.34 (8.24–8.63) |
| batch | decode | 850 | 980 / 2,408 | kryo | 166 | 2,014 / 936 | 1.98 (1.86–2.00) |
| batch | decode | 850 | 980 / 2,408 | fory | 235 | 6,349 / 8,240 | 6.37 (6.28–6.59) |
| batch | encode | 850 | 1,100 / 2,360 | td | 850 | 3,342 / 4,216 | 3.01 (2.92–3.03) |
| batch | encode | 850 | 1,100 / 2,360 | smallrye | 850 | 6,204 / 9,840 | 5.51 (5.14–5.65) |
| batch | encode | 850 | 1,100 / 2,360 | jdk | 850 | 5,715 / 7,368 | 5.24 (4.70–5.34) |
| batch | encode | 850 | 1,100 / 2,360 | kryo | 166 | 2,111 / 176 | 1.83 (1.81–1.91) |
| batch | encode | 850 | 1,100 / 2,360 | fory | 235 | 5,375 / 7,448 | 4.80 (4.78–5.04) |

### Java probe on JVM (3 fork(s))

| Case | Op | Plan bytes | Plan ns / B | Peer | Peer bytes | Peer ns / B | Peer / Plan |
| --- | --- | ---: | ---: | --- | ---: | ---: | ---: |
| text | decode | 359 | 26 / 392 | td | 359 | 24 / 392 | 0.97 (0.93–1.01) |
| text | decode | 359 | 26 / 392 | smallrye | 359 | 275 / 1,592 | 11.59 (11.29–11.68) |
| text | decode | 359 | 26 / 392 | jdk | 359 | 248 / 2,416 | 10.31 (9.78–10.65) |
| text | decode | 359 | 26 / 392 | kryo | 356 | 71 / 392 | 2.96 (2.77–3.05) |
| text | decode | 359 | 26 / 392 | fory | 357 | 30 / 504 | 1.22 (1.14–1.32) |
| text | encode | 359 | 50 / 1,112 | td | 359 | 50 / 1,112 | 1.01 (0.99–1.01) |
| text | encode | 359 | 50 / 1,112 | smallrye | 359 | 366 / 2,000 | 7.48 (7.27–7.58) |
| text | encode | 359 | 50 / 1,112 | jdk | 359 | 194 / 2,480 | 3.97 (3.12–4.22) |
| text | encode | 359 | 50 / 1,112 | kryo | 356 | 155 / 376 | 3.05 (3.03–3.12) |
| text | encode | 359 | 50 / 1,112 | fory | 357 | 26 / 376 | 0.52 (0.51–0.54) |
| unicode | decode | 583 | 321 / 2,232 | td | 583 | 342 / 2,232 | 1.00 (0.99–1.03) |
| unicode | decode | 583 | 321 / 2,232 | smallrye | 583 | 598 / 3,640 | 1.81 (1.78–1.81) |
| unicode | decode | 583 | 321 / 2,232 | jdk | 583 | 582 / 4,128 | 1.77 (1.72–1.80) |
| unicode | decode | 583 | 321 / 2,232 | kryo | 556 | 328 / 1,064 | 0.98 (0.97–1.02) |
| unicode | decode | 583 | 321 / 2,232 | fory | 677 | 36 / 824 | 0.11 (0.11–0.12) |
| unicode | encode | 583 | 431 / 1,288 | td | 583 | 424 / 1,288 | 0.98 (0.95–1.02) |
| unicode | encode | 583 | 431 / 1,288 | smallrye | 583 | 512 / 2,448 | 1.18 (1.17–1.20) |
| unicode | encode | 583 | 431 / 1,288 | jdk | 583 | 680 / 3,096 | 1.43 (1.31–1.71) |
| unicode | encode | 583 | 431 / 1,288 | kryo | 556 | 252 / 576 | 0.60 (0.57–0.63) |
| unicode | encode | 583 | 431 / 1,288 | fory | 677 | 42 / 696 | 0.09 (0.09–0.10) |
| bytes | decode | 4123 | 111 / 4,208 | td | 4123 | 118 / 4,208 | 1.06 (1.00–1.11) |
| bytes | decode | 4123 | 111 / 4,208 | smallrye | 4123 | 355 / 8,696 | 3.16 (3.00–3.24) |
| bytes | decode | 4123 | 111 / 4,208 | jdk | 4123 | 717 / 6,520 | 6.36 (6.01–6.51) |
| bytes | decode | 4123 | 111 / 4,208 | kryo | 4100 | 128 / 4,112 | 1.13 (1.06–1.15) |
| bytes | decode | 4123 | 111 / 4,208 | fory | 4101 | 138 / 4,224 | 1.25 (1.01–1.33) |
| bytes | encode | 4123 | 184 / 4,144 | td | 4123 | 182 / 4,144 | 1.01 (0.94–1.05) |
| bytes | encode | 4123 | 184 / 4,144 | smallrye | 4123 | 493 / 14,040 | 2.60 (2.58–2.79) |
| bytes | encode | 4123 | 184 / 4,144 | jdk | 4123 | 567 / 13,856 | 3.01 (2.95–3.06) |
| bytes | encode | 4123 | 184 / 4,144 | kryo | 4100 | 222 / 4,120 | 1.19 (1.17–1.27) |
| bytes | encode | 4123 | 184 / 4,144 | fory | 4101 | 205 / 4,120 | 1.09 (1.08–1.17) |
| record | decode | 143 | 31 / 136 | td | 143 | 231 / 1,064 | 7.21 (7.13–7.79) |
| record | decode | 143 | 31 / 136 | smallrye | 143 | 746 / 2,856 | 23.54 (22.87–27.79) |
| record | decode | 143 | 31 / 136 | jdk | 143 | 1,407 / 3,688 | 43.92 (42.38–47.47) |
| record | decode | 143 | 31 / 136 | kryo | 9 | 56 / 80 | 1.74 (1.70–1.90) |
| record | decode | 143 | 31 / 136 | fory | 12 | 36 / 192 | 1.17 (1.08–1.33) |
| record | encode | 143 | 34 / 360 | td | 143 | 132 / 888 | 3.92 (3.82–4.01) |
| record | encode | 143 | 34 / 360 | smallrye | 143 | 394 / 2,512 | 11.75 (11.58–12.22) |
| record | encode | 143 | 34 / 360 | jdk | 143 | 242 / 2,976 | 7.20 (6.91–7.40) |
| record | encode | 143 | 34 / 360 | kryo | 9 | 52 / 32 | 1.55 (1.50–1.63) |
| record | encode | 143 | 34 / 360 | fory | 12 | 26 / 32 | 0.79 (0.71–0.83) |
| cycle | decode | 147 | 28 / 136 | td | 147 | 220 / 1,064 | 7.86 (7.86–8.53) |
| cycle | decode | 147 | 28 / 136 | smallrye | 147 | 681 / 2,856 | 25.20 (24.33–25.45) |
| cycle | decode | 147 | 28 / 136 | jdk | 147 | 1,308 / 3,688 | 48.18 (46.11–48.66) |
| cycle | decode | 147 | 28 / 136 | kryo | 9 | 54 / 80 | 2.01 (1.90–2.10) |
| cycle | decode | 147 | 28 / 136 | fory | 13 | 38 / 192 | 1.41 (1.37–1.41) |
| cycle | encode | 147 | 34 / 368 | td | 147 | 128 / 896 | 3.78 (3.59–3.83) |
| cycle | encode | 147 | 34 / 368 | smallrye | 147 | 394 / 2,520 | 11.72 (11.10–11.88) |
| cycle | encode | 147 | 34 / 368 | jdk | 147 | 241 / 2,984 | 7.05 (6.64–7.28) |
| cycle | encode | 147 | 34 / 368 | kryo | 9 | 57 / 32 | 1.69 (1.60–1.71) |
| cycle | encode | 147 | 34 / 368 | fory | 13 | 27 / 32 | 0.79 (0.71–0.90) |
| batch | decode | 850 | 735 / 2,736 | td | 850 | 1,942 / 3,928 | 2.59 (2.56–2.71) |
| batch | decode | 850 | 735 / 2,736 | smallrye | 850 | 3,945 / 14,960 | 5.28 (5.15–5.51) |
| batch | decode | 850 | 735 / 2,736 | jdk | 850 | 5,372 / 9,920 | 7.23 (7.17–7.35) |
| batch | decode | 850 | 735 / 2,736 | kryo | 166 | 1,191 / 1,216 | 1.60 (1.56–1.66) |
| batch | decode | 850 | 735 / 2,736 | fory | 235 | 452 / 1,632 | 0.64 (0.59–0.67) |
| batch | encode | 850 | 561 / 2,392 | td | 850 | 1,564 / 4,528 | 2.68 (2.65–3.08) |
| batch | encode | 850 | 561 / 2,392 | smallrye | 850 | 2,625 / 8,104 | 4.58 (4.43–5.06) |
| batch | encode | 850 | 561 / 2,392 | jdk | 850 | 1,680 / 7,568 | 2.93 (2.87–3.14) |
| batch | encode | 850 | 561 / 2,392 | kryo | 166 | 913 / 184 | 1.54 (1.49–1.77) |
| batch | encode | 850 | 561 / 2,392 | fory | 235 | 505 / 2,400 | 0.89 (0.88–0.94) |
