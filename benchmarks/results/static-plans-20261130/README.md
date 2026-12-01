# Native Image static-plan borrow probe

One macOS arm64 host (Apple M5 Max), GraalVM CE from the repository’s 25.5.5-elide.31 distribution, optimization level 2, compatibility architecture, Serial GC, no PGO. The executable uses generated plan holders. Each fork discards two warm-up rounds, then runs seven rounds with alternating borrow/reference order. The table reports the median of five per-fork medians. Bytes are Java heap allocations per operation from a thread allocation counter calibrated against an escaped 1 MiB array.

| Workload | Borrow ns/op | Reference ns/op | Borrow B/op | Reference B/op |
| --- | ---: | ---: | ---: | ---: |
| rkyv validate and select four of 1,024 u32s | 22.5 | 265.8 | 56 | 4,464 |
| rkyv validate and sum all 1,024 u32s | 1,164.1 | 481.5 | 56 | 4,464 |
| Cap’n Proto open frame, read ID and payload size | 56.0 | 76.3 | 312 | 312 |

Both rkyv routes pin and validate the same heap archive on every operation. The reference then materializes an int array. Sparse reads benefit from avoiding that copy. The contiguous owned array scans faster for the dense sum. Cap’n Proto compares the TruffleData plan with upstream Java 0.1.16 `Serialize.read(frame.duplicate()).getRoot(factory)` on the same valid, single-segment heap frame containing a 4 KiB payload. Both routes read the payload size. This workload does not scan its bytes.

[Raw rounds](svm.csv) also include the preceding rkyv implementation using the transitioning import for all sizes. Executables ran in alternating order across five pairs of forks. Selecting the bounded leaf for archives up to 64 KiB moved the sparse borrow from 26.7 to 22.5 ns/op. The dense borrow was essentially unchanged (1,163.5 to 1,164.1 ns/op). The kernel enforces the leaf bound and uses the same projection validator in both imports.

Run the final probe with:

```sh
bazelisk build --config=local //tests/staticplans:native
bazel-bin/tests/staticplans/static_plans --measure
```

These are end-to-end AOT consumer measurements. JVM, mapped-file throughput, multi-segment throughput, Truffle guest compiled graphs and other platforms were outside the timing run. Mapped-file lifetime, multi-segment reads and JVM parity have separate acceptance checks.
