# Arrow IPC stream comparison

This test-only pair compares the public TruffleData `SvmArrow` path with Apache Arrow Java
20.0.0 over the same uncompressed, single-batch stream in a heap array. The images are
separate so each pays for its own reachable code. Neither benchmark starts a guest context.
The results cover these two APIs and this input representation. They leave other competitors,
direct or mapped input, files, compressed streams and guest performance open.

Build both images in a single Bazel invocation, following the repository's serialization rule.
Use `--config=local` on Apple Silicon. Linux builds can use `--config=remote` or
`--config=remote_arm64`. Run on matching hardware with Python 3 and GNU time on Linux
or the system time utility on macOS.

```sh
bazelisk build --config=local //benchmarks/comparison/arrow:{td_svm,stock_svm}
bin=bazel-bin/benchmarks/comparison/arrow
python3 benchmarks/comparison/arrow/pair.py "$bin/arrow-td" "$bin/arrow-stock" \
  --smoke --output build/arrow-smoke.json
python3 benchmarks/comparison/arrow/pair.py "$bin/arrow-td" "$bin/arrow-stock" \
  --revision "$(git rev-parse HEAD)" --fixtures ascii mixed long varied --output build/arrow-pairs.json
python3 benchmarks/comparison/arrow/pair.py "$bin/arrow-td" "$bin/arrow-stock" \
  --revision "$(git rev-parse HEAD)" --fixtures ascii mixed long varied --stock-validation default \
  --output build/arrow-default.json
```

Use a source label identifying local changes when measuring a dirty tree. Preserve the
Bazel invocation, SDK and build log alongside the report. Both targets request the pinned
toolchain, O2, serial GC and compatibility ISA. Neither uses a PGO profile. The harness sets
`-Xmx256m` for each image. The Java comparison uses the Unsafe allocator with a 512 MiB
limit and explicit reachability metadata. Arrow Java can print SLF4J and Unsafe warnings.

For the fast interoperability check, `bazelisk test //benchmarks/comparison/arrow:native_smoke`
runs every fixture at 32 and 1,024 rows without measuring time. Run
`python3 -B -m unittest discover -s benchmarks/comparison/arrow` to check the driver's
RSS normalization, cross-read failures, sample validation and paired summaries.

## CodSpeed

To save the same checked measurements in a local CodSpeed profile, run the
wall-time adapter from the repository root. It accepts the same arguments as
`pair.py` and reports nanoseconds per stream. Each identity includes the engine,
validation mode, input shape, row count and stage. Use the raw JSON for paired
ratios and peak RSS. The adapter exports individual time windows to CodSpeed.

```sh
bin=bazel-bin/benchmarks/comparison/arrow
mkdir -p build
profiles=$(mktemp -d "$PWD/build/arrow-wall.XXXXXX")
for mode in default full; do
  CODSPEED_PROFILER_ENABLED=false codspeed run -m walltime --skip-upload \
    --profile-folder "$profiles/$mode" -- \
    python3 -B tools/bench/arrow_metrics.py "$bin/arrow-td" "$bin/arrow-stock" \
    --revision "$(git rev-parse HEAD)" --fixtures ascii mixed long varied \
    --stock-validation "$mode" --output "build/arrow-$mode.json"
done
```

The [continuous suite](../../../docs/BENCHMARKS.md#arrow-ipc-simulation) uses
fixed work for instruction counts and separate whole-process memory runs.

## Work

The default mixed fixture has signed 64-bit IDs, nullable doubles, packed booleans and
UTF-8 labels, with independent null patterns and a mix of empty strings, Latin text,
Japanese and supplementary characters. The other three cases contain no nulls.
`ascii` uses short labels. `long` uses a common multilingual prefix with a
decimal suffix. `varied` uses seeded multilingual text with all four UTF-8 widths
and no common prefix. Each runs at 32, 1,024 and 65,536 rows by default. To focus a run, use
`--fixtures mixed --rows 1024`. Arrow Java generates the input in a separate process.

| Stage | Timed operation per stream |
|---|---|
| `decode` | Open and validate one stream, read four projected IDs and release the batch and reader |
| `scan` | Same operation plus a complete typed checksum over IDs, raw double bits, booleans, nulls and materialized string hashes |
| `encode` | Write prepared columns into a reusable heap array, including schema, batch and end marker, and consume the length and a sample byte |

The TruffleData codec keeps one layout cache and borrows the immutable input through
batch close. Arrow Java reuses one allocator and uses a direct array-to-channel adapter.
The default harness mode (`--stock-validation full`) enables `setValidateBatches(true)`
before loading. The second run (`--stock-validation default`) leaves the reference
reader's optional batch validation off. Both modes fully validate TruffleData inputs.
Keep the two controls separate. The channel reader copies the body to
Arrow-managed storage. Both paths check shape, consume one stream and close resources.
These measured lifetimes permit immediate consumption only. The cost of an independent
TruffleData copy or snapshot requires a separate case.

Each encoder starts with a live batch prepared once from the same input. TruffleData
uses `encode(batch, out)`. Arrow Java writes a new stream with `start`, `writeBatch`, `end`
and `close` against a reusable destination array. Creating columns from application rows
and writing files are outside the timer. The driver checks the end marker and runs both
readers on each writer's result in fresh processes. Each timed process saves its last
stream after timing. Its SHA-256 must match that writer's checked output. Distinct writers
can legally differ in padding or metadata. The scan checksum tests the consumed values.
See [ArrowOracle](../../../arrow/tests/ArrowOracle.java) for separate interoperability tests.

## Interpreting results

Each stage alternates process order across five pairs by default. Linux processes inherit
one selected CPU from the current affinity mask. The Darwin scheduler places its own
threads. Avoid other loads and keep hosts and operating systems separate. Each process
does one preliminary call, then three warmup and five measured windows. A window repeats
the same stream `clamp(floor(2 MiB / input bytes), 2, 1024)` times. This measures repeated
hot inputs. The report retains raw elapsed times, thread heap byte deltas, binary hashes,
harness hashes, inputs and output digests. It summarizes medians of process medians and
paired TruffleData / Java ratios with observed ranges. A ratio below one favors TruffleData.
A short run on a shared host may not resolve close differences.

`peak_rss_bytes` covers the whole process, including startup, file input, preparation,
warmup, all measured work and final output verification I/O. Linux GNU time reports KiB
and Darwin time reports bytes. The driver normalizes both to bytes. The Java counter
excludes native and off-thread allocations. Peak RSS does not measure retained capacity,
idle memory, post-close growth or total allocation. The five elapsed windows also do not
estimate per-request tail latency.
