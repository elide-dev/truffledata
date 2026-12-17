#!/usr/bin/env bash
# One Linux host, one logical CPU, no concurrent timers. Preserve raw samples by revision.
set -euo pipefail
images=${1:-bazel-bin/benchmarks/comparison}
out=${2:-build/payloads}
# Do not overwrite partial results or mix samples from two revisions.
mkdir -p "$(dirname "$out")"
mkdir "$out"
export TRUFFLEDATA_BENCH_REVISION=${TRUFFLEDATA_BENCH_REVISION:-$(git rev-parse HEAD)}
printf '%s\n' "$TRUFFLEDATA_BENCH_REVISION" > "$out/revision"
cpu=$(python3 -c 'import os; print(min(os.sched_getaffinity(0)))')
bench=(taskset -c "$cpu" python3)
"${bench[@]}" tools/bench/rpc_pair.py "$images/rpc-comparison" "$out/rpc.json"
groups=full:decode,full:resident,full:interpret,full:peak,large:decode,sparse:decode,sparse:first,holdout:resident
for size in {ascii,utf8}-{16,256,4096}; do groups+=",text-$size:resident"; done
"${bench[@]}" tools/bench/consumer.py --runtime svm --pin \
  --binary candidate="$images/truffledata-consumer" \
  --engines candidate=stock,stock-interop,generated-owned,generated-static,slab,slab-session \
  --groups "$groups" --source "$TRUFFLEDATA_BENCH_REVISION" --output "$out/protobuf"
export TEST_UNDECLARED_OUTPUTS_DIR=$out/json
mkdir -p "$TEST_UNDECLARED_OUTPUTS_DIR"
"${bench[@]}" benchmarks/comparison/json_measure.py "$images/json-comparison"
"${bench[@]}" benchmarks/comparison/json_io_pair.py "$images/json-io-comparison"
"${bench[@]}" benchmarks/comparison/json_io_pair.py --latency "$images/json-io-comparison"
