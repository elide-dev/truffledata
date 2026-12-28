#!/usr/bin/env bash
set -euo pipefail
cd "${TEST_SRCDIR}/${TEST_WORKSPACE}"
for validation in full default; do
  python3 benchmarks/comparison/arrow/pair.py "$1" "$2" \
    --smoke --fixtures ascii mixed long varied --rows 32 1024 --stock-validation "$validation" \
    --output "$TEST_TMPDIR/arrow-smoke-$validation.json"
done
