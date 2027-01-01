# Serialization benchmarks

The [Java peer comparison](../results/serialization-kryo-20270101/README.md) measures the optimized Java string and flat-object paths. The [initial build-time plan comparison](../results/serialization-plans-20270101/README.md) and [original baseline](../results/serialization-20270101/README.md) cover Java Object Serialization and Node's V8 format. These are single-threaded, in-memory codec measurements. They exclude startup, registration, class generation, I/O, graph snapshots and Truffle interop.

## Reproduce

Use the project's GraalVM JDK 25 with Native Image, Python 3.10+ and Node 26. Set `JAVA_HOME` to the GraalVM directory. Run from the repository root with exclusive Bazel access.

```sh
python3 benchmarks/serialization/run.py --smoke
python3 benchmarks/serialization/run.py --built
python3 benchmarks/serialization/run.py --summary build/serialization-bench
```

The default build uses Bazelisk with the local configuration to produce core, JVM and V8 publication jars plus the two generated plan holders and their two contract jars from `//benchmarks/plans`. The runner verifies the SHA-256 of each benchmark dependency from the local Maven cache or Maven Central. No production library depends on a peer. Use `--built` to reuse existing artifacts, `--bazel-bin PATH` for an alternate output location and `--version` to select a version if several are present. Use `--jvm-jar PATH` to substitute a locally built JVM codec for a comparison. The runner prints all seven TruffleData jar hashes.

The smoke run generates the Node fixtures, compiles the benchmark, builds the native executable and verifies every case on the JVM and Native Image. It also checks the Native Image class initialization report for both generated holders, their contract classes, plan types and precomputed metadata types. A full run also writes `samples.csv` and `node.csv` under `build/serialization-bench`. The summary checks sample counts, order, sizes and elapsed times. To regenerate the report from the captured data alone, run

```sh
python3 benchmarks/serialization/run.py --summary benchmarks/results/serialization-kryo-20270101 --probe 3 --probe-peers td,smallrye,jdk,kryo,fory --probe-jvm
python3 benchmarks/serialization/run.py --summary benchmarks/results/serialization-plans-20270101
python3 benchmarks/serialization/run.py --summary benchmarks/results/serialization-20270101
```

## Focused Java probes

Use `--probe 1` for a quick Native Image comparison of the generated JVM plan with Kryo, or `--probe 3` for three fresh processes. Both run all twelve Java encode and decode cases with the same fixture checks, warmup and timing windows as a full capture. The probe skips Node and V8. It checks the Java fixtures on both runtimes and times Native Image by default.

```sh
python3 benchmarks/serialization/run.py --built --probe 1
python3 benchmarks/serialization/run.py --built --probe 3 --probe-peers td,kryo --probe-jvm
python3 benchmarks/serialization/run.py --summary build/serialization-bench --probe 3 --probe-peers td,kryo --probe-jvm
```

`--probe-peers` accepts a comma-separated list of `td` (ordinary TruffleData), `smallrye`, `jdk`, `kryo`, `fory` and `session`. The plan and selected peers rotate through the first position in each window. Add `--probe-jvm` to time HotSpot too. Each probe replaces only the probe samples in `build/serialization-bench/kryo-probe.csv`. Copy that file before the next probe to retain a run. Repeat the same fork count, peers in order and runtime flags with `--summary DIR` to regenerate its tables.

The summary shows each wire size, median nanoseconds and allocated bytes per operation, and the median paired peer time divided by plan time. Values above 1 favor the plan. With three forks the summary includes the range of fork medians. Use a single fork for iteration and repeat promising changes across multiple forks.

## Allocation and peak RSS

The [memory comparison](../results/serialization-memory-20270101/README.md) includes both
the shareable plan and a thread-confined `session` with bounded scratch storage.
The `session` probe uses the same complete streams and returns independent results.
The full comparison keeps its original engine order.

Run the following after building the jars. The first command rebuilds the shared
Native Image executable, verifies all Java fixtures and records allocation and
latency. The RSS scripts require Linux or macOS. Run them with the same GraalVM JDK.

```sh
python3 benchmarks/serialization/run.py --built --probe 3 --probe-peers session,kryo,smallrye --probe-jvm
python3 benchmarks/serialization/rss.py build/serialization-bench/bench
python3 benchmarks/serialization/rss_images.py
python3 benchmarks/serialization/rss.py build/serialization-bench/rss --isolated --output build/serialization-bench/isolated.csv
python3 benchmarks/serialization/memory_summary.py benchmarks/results/serialization-memory-20270101
```

The shared executable includes peer startup and preflight. Pass `--baseline PATH`
to include the plan in an earlier RSS-capable executable. For isolated images,
the JVM generates both sets of fixtures and verifies round trips before compilation.
Only the relevant codec libraries and their metadata are on each image builder's
classpath. Each executable reads its own inputs and checks the encoded bytes before
repeating each operation. Both setups retain the most recent result.

Each process runs all twelve operations the same number of times. The parent reads
peak resident memory with `wait4` and normalizes units to bytes. The scripts rotate
process order twice through all engines and report medians. The peak includes
startup, live values, code and the collector's heap usage. It depends on heap
settings and collection timing. Allocation per operation comes from the separate
timed probe.

## Build-time plans

The [static plan generator](../../docs/STATIC_PLANS.md#jvm-and-v8-serialization) builds typed `JvmRecord.PLAN` and `V8Record.PLAN` constants. [JvmContract](../plans/JvmContract.java) supplies the row and row-array descriptors. [V8Contract](../plans/V8Contract.java) supplies the ordered keys `id`, `name`, `active`, `self`. Both plans use the ordinary default limits. Scalars and byte payloads are controls without these descriptors or properties. The JVM initializes the holders on first use outside timing.

The two TruffleData decoders receive identical wire bytes. Each encoder gets a graph from its own decoder. This lets the Java plan reuse the exact descriptors it recognized while reading. Before timing, the harness also cross-checks both encoders against graphs read by the other decoder. Planned and ordinary paths must all reproduce the original wire bytes. Plan compilation and class initialization are outside the timed windows.

The current summary pairs runtime and plan operations, then compares the plan with the peers. The earlier capture has no plans, so its tables compare the ordinary codec with the peers. Use within-run ratios for performance decisions.

## What the Java comparisons measure

Each operation writes one independently decodable, owned byte array or reads a complete root. The benchmark prepares each implementation's input graph and wire bytes outside timing. It uses only trusted objects constructed in the harness. No external Java object streams enter the JDK, Kryo or Fory readers. The benchmark registers the local fixture types for Native Image. The TruffleData codec has no registration requirement.

* TruffleData and [SmallRye Serial 1](https://github.com/smallrye/smallrye-serial#usage) read identical JDK-produced streams into inert values. SmallRye uses its stream reader and writer directly. TruffleData decodes all slots and builds editable field maps on demand for flat classes. The timed encode path uses a decoded graph before accessing the maps. The measurements exclude the cost of requesting maps, editing fields or exposing them to a guest.
* The JDK uses fresh `ObjectInputStream` and `ObjectOutputStream` instances with ordinary serializable classes. Like SmallRye, it flushes the output and copies the result into an owned byte array. Its live class binding differs from the inert codecs.
* [Kryo 5.7.1](https://github.com/EsotericSoftware/kryo/releases/tag/kryo-parent-5.7.1) uses required registration, reference tracking, the stock field and array serializers, a row constructor, reusable input and output buffers, `writeClassAndObject` and `readClassAndObject`. The writer returns an owned copy.
* [Apache Fory 1.7.8](https://fory.apache.org/docs/object-serialization/java/graalvm/) uses one registered Java-mode instance, schema evolution disabled and reference tracking including strings. The harness checks that the JVM uses a generated row serializer and Native Image uses Fory's built-in object serializer.

Kryo and Fory have their own binary formats and return typed objects. Their registered layouts reduce metadata on the wire. The second table for each runtime includes their payload sizes. Neither can replace a Java object-stream reader for existing data.

Before timing, TruffleData must reproduce the JDK bytes exactly. SmallRye uses dots in reference signatures where the JDK uses slashes, so its output must have the same length and reproduce the original bytes through a trusted JDK read and write. Kryo and Fory must reproduce the same JDK bytes after decoding their own formats. These checks cover field values, shared references, repeated strings and cycles.

| Case | Value |
| --- | --- |
| text | 352 ASCII characters |
| unicode | 24 repetitions of München, a space, 東京, a space, a rocket and NUL |
| bytes | 4,096 bytes cycling through all 256 values |
| record | An ordinary row with an integer, boolean, string and null link |
| cycle | The same row linked to itself |
| batch | 32 distinct rows sharing a string, all linked to the first row |

## V8 and timing

Node's `v8.serialize` produces the inputs for both TruffleData runs. Node uses a Buffer for the byte payload. The object has three properties and the cycle adds a self-reference. The Java and Node checks require byte-for-byte re-encoding for these four fixtures. Node runs in separate processes with its own heap, runtime and buffer semantics. Its medians provide context only.

Three processes per runtime each warm up an operation for four 60 ms windows and measure eight 80 ms windows. Java engines share a process and rotate first position by round and fork. Every eighth operation checks the clock. The harness retains each result, using a volatile reference in Java. It samples allocated bytes on the measuring thread outside the clock interval. The Java heap limit is 256 MiB. Native Image uses O2, the compatibility architecture, Serial GC and no PGO. The runner leaves JVM GC selection at its default.

The summary shows median nanoseconds per operation and allocated bytes per operation across 24 windows. Each ratio is the median of 24 paired time ratios. Above 1 favors the plan in current results and ordinary TruffleData in the original baseline. Parentheses show the range of the three per-process median ratios. No statistical confidence interval is estimated.
