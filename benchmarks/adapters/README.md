# Runtime adapter comparisons

These are paired codec measurements using generated inputs modeled on [Elide runtime at c4098d0a33](https://github.com/elide-dev/runtime/tree/c4098d0a33d13607d73707d30730bf589e57912c). They exclude file access, ZIP handling, downstream indexing, dependency resolution and startup. See the [optimized capture](../results/adapters-20261229-optimized/README.md) and the [first capture](../results/adapters-20261229/README.md) for raw measurements and limitations.

## Migration candidates

- [RecipePreconditions](https://github.com/elide-dev/runtime/blob/c4098d0a33d13607d73707d30730bf589e57912c/packages/base/main/dev/elide/index/rewrite/RecipePreconditions.kt#L30-L66) reads a JSON facet containing lists of conditions keyed by recipe name. The Kotlin comparisons use that shape with 16 entries and optional members. `facet-read` takes the runtime's String path. `facet-write` measures compact output. `facet-utf8` and `facet-session` explore consuming the original bytes directly, compared with strict UTF-8 decoding plus stock Json. Only the last case reuses a native parser across operations.
- The same code consumes a full YAML stream. `recipe-stream` collects eight OpenRewrite-style documents using a fresh loader per stream and compares the complete lists. Keep runtime's 1 MiB metadata guard. The adapter rejects aliases and non-string keys.
- [ProjectSbom.npmPart](https://github.com/elide-dev/runtime/blob/c4098d0a33d13607d73707d30730bf589e57912c/packages/base/main/dev/elide/project/export/ProjectSbom.kt#L708-L729) parses an Aube lockfile to a map. `aube-load` creates each loader, decodes a 128-package map with resolutions and dependency snapshots, and closes the adapter inside each operation. Engine's code-point limit and TruffleData's byte limit differ. The fixture is ASCII and fits both.
- [ForeignScriptResolver](https://github.com/elide-dev/runtime/blob/c4098d0a33d13607d73707d30730bf589e57912c/packages/base/main/dev/elide/project/ForeignScriptResolver.kt#L107-L116) reads just the scripts map. `scripts-read` ignores 64 dependencies. Its [package parser](https://github.com/elide-dev/runtime/blob/c4098d0a33d13607d73707d30730bf589e57912c/packages/base/main/dev/elide/project/manifest/codec/NodeManifestCodec.kt) also accepts comments, trailing commas and lenient syntax. The test uses their strict intersection. Replacing the full parser would change accepted input.
- `jackson-tree` and `jackson-utf8` use Jackson 2 ObjectMapper.readTree on the same package manifest as a String or UTF-8 bytes. These are controls. The reviewed runtime revision pins Jackson dependencies but has no direct ObjectMapper call in its Kotlin or Java sources.

The [shared Kotlin JSON codec](https://github.com/elide-dev/runtime/blob/c4098d0a33d13607d73707d30730bf589e57912c/packages/base/main/dev/elide/codec/json/JSON.kt) exposes concrete Json and configures absent nulls and polymorphism. Keep it for those contracts. Runtime's [guest YAML kernel](https://github.com/elide-dev/runtime/blob/c4098d0a33d13607d73707d30730bf589e57912c/packages/base/main/dev/elide/yaml/YamlKernel.java#L37-L62) already selects TruffleData on supported targets and needs rich event semantics. This comparison targets the separate host loaders. Runtime's [dependency catalog](https://github.com/elide-dev/runtime/blob/c4098d0a33d13607d73707d30730bf589e57912c/tools/deps.mts) still pins TruffleData 0.32.0. Align the full set before consuming new artifacts.

## Run

Use the repository build prerequisites, Python 3.10+, Kotlin 2.5.0 and the matching Elide GraalVM JDK 25 on PATH. Run from the repository root with exclusive Bazel access.

```sh
python3 benchmarks/adapters/run.py --smoke
python3 benchmarks/adapters/run.py --built
python3 benchmarks/adapters/run.py --summary build/adapter-bench/samples.csv
```

Without `--built`, the script builds local release jars and static archives through Bazelisk. It checks the Kotlin plugin and peer library hashes against pinned values or maven_install.json, using the local Maven cache or Maven Central. Use `--built` only while bazel-bin still points at those local outputs. The harness runs the generated Kotlin consumer on the JVM, then compares both implementations on the JVM and Native Image. Each pair checks equal outputs outside timing. A mismatch fails the run.

Both implementations share a process and the same input per case. The harness reuses mappers and generated serializers, writes each completed result to a volatile reference and checks time every eight operations. Each process warms each side for four 60 ms windows, then measures eight pairs of 80 ms windows. First position alternates by round and fork. Three fresh processes per runtime yield 24 pairs per case. Native Image uses O2, compatibility target and no PGO. JSON byte inputs select JsonInputFeature. YAML uses the static backend on Native Image and the Java kernel backed by Engine on JVM.

Each case repeats the same workload. Kotlin writes can reuse verified punctuation and field names. Jackson can reuse field names and, on the static UTF-8 path, a layout learned from a native parse. Each operation still consumes the input and produces new values. These timings include steady-state matches and exclude first-use learning. They do not predict the cost of switching schemas, changing map keys or reading an entire Elide project.
