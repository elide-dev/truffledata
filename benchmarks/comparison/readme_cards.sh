#!/usr/bin/env bash
set -euo pipefail
cd "${TEST_SRCDIR}/${TEST_WORKSPACE}"
out=$TEST_UNDECLARED_OUTPUTS_DIR
cpu=$(python3 -c 'import os; print(min(os.sched_getaffinity(0)))')
taskset -pc "$cpu" $$ >/dev/null
d=benchmarks/comparison
# Each suite uses its existing fixture generator, tier probes, checksums and fork counts.
for shard in 4 5 8; do
  TEST_UNDECLARED_OUTPUTS_DIR="$out/json-$shard" TEST_TOTAL_SHARDS=9 TEST_SHARD_INDEX=$shard \
    python3 "$d/json_typed_pair.py" "$1" "$1"
done
python3 tools/bench/consumer.py --runtime svm --pin --binary "candidate=$2" \
  --engines candidate=stock,stock-interop,generated-owned,generated-static,slab,slab-session \
  --groups full:decode,full:resident,large:decode,full:interpret,full:peak \
  --source "${TRUFFLEDATA_BENCH_REVISION:-working-tree}" --output "$out/protobuf"
for shard in 1 2; do
  TEST_UNDECLARED_OUTPUTS_DIR="$out/yaml-$shard" TEST_TOTAL_SHARDS=4 TEST_SHARD_INDEX=$shard \
    python3 "$d/yaml_pair.py" "$4" "$4"
done
for shard in 1 5; do
  CSV_PAIR_ENGINES='^(typed/(truffledata-plan(-static)?-native|kernel-native|fastcsv)|strings/(truffledata-batch(-owned)?-native|kernel-native|fastcsv|jackson))$' \
    TEST_UNDECLARED_OUTPUTS_DIR="$out/csv-$shard" TEST_TOTAL_SHARDS=8 TEST_SHARD_INDEX=$shard \
    python3 "$d/csv_pair.py" "$3" "$3"
done
