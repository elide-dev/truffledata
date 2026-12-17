#!/usr/bin/env bash
set -euo pipefail
cd "${TEST_SRCDIR}/${TEST_WORKSPACE}"
exec python3 - "$@" <<'PY'
import json
import math
import os
from pathlib import Path
import subprocess
import sys

consumer, document, rpc = sys.argv[1:]
output = Path(os.environ['TEST_UNDECLARED_OUTPUTS_DIR'])
output.mkdir(parents=True, exist_ok=True)
print(os.uname(), flush=True)


def measure(binary, engine, *args):
    path = output / ('-'.join((engine, *args)) + '.json')
    run = subprocess.run([binary, engine, *args], stdout=subprocess.PIPE, text=True)
    print(run.stdout, end='', flush=True)
    run.check_returncode()
    raw, = (line for line in run.stdout.splitlines() if line.startswith('{'))
    path.write_text(raw + '\n')
    row = json.loads(raw)
    if row['engine'] != engine:
        raise ValueError(f'Unexpected engine in {path}')
    return row


def compare(binary, engines, *args):
    checksums = set()
    for engine in engines:
        row = measure(binary, engine, *args, 'time')
        samples = row['ns_per_row']
        if (row['runtime'] != 'svm' or row['stage'] != args[-1] or row['rows'] != 32
                or (binary == consumer and row['mode'] != args[0])
                or not isinstance(row['checksum'], int)
                or len(samples) != 3 or not all(math.isfinite(t) and t > 0 for t in samples)):
            raise ValueError(f'Invalid samples for {engine}')
        checksums.add(row['checksum'])
    if len(checksums) != 1:
        raise ValueError(f'Checksum mismatch for {engines}')
    return checksums.pop()


# Decode reports the source checksum. Resident consumes and validates the decoded rows.
full = ['stock', 'generated-owned', 'slab-session']
if compare(consumer, full, 'full', 'decode') != compare(consumer, full, 'full', 'resident'):
    raise ValueError('Different full fixtures for decode and resident')
compare(consumer, ['stock', 'slab-session'], 'text-utf8-4096', 'resident')
compare(document, ['jackson-tree', 'simdjson-generic-interop', 'simdjson-generic-projected'], 'ingest')
compare(document, ['fastjson2-numeric-double-all', 'simdjson-numeric-all'], 'ingest')

# RpcComparison itself requires a checksum of 42 per operation before reporting its timings.
for engine in ('stock-direct', 'td-direct', 'stock-direct-unknown', 'td-direct-unknown',
               'stock-write', 'td-write', 'js-reply'):
    row = measure(rpc, engine)
    if not (math.isfinite(row['ns']) and row['ns'] > 0 and 0 <= row['p50'] <= row['p95'] <= row['p99']):
        raise ValueError(f'Invalid RPC samples for {engine}')
PY
