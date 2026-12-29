"""Fresh-process SVM JSON comparisons; keep raw samples and fork identity."""
import hashlib
import itertools
import json
import math
import os
from pathlib import Path
import platform
import random
import statistics
import subprocess
import sys

binary = Path(sys.argv[1]).resolve()
output = Path(os.environ['TEST_UNDECLARED_OUTPUTS_DIR'])
output.mkdir(parents=True, exist_ok=True)
binary_sha256 = hashlib.sha256(binary.read_bytes()).hexdigest()

def numeric_checksum(i, all_points=False):
    """JsonFixture.numericChecksum(i), derived independently from the generator's formulas."""
    mask = (1 << 64) - 1
    points = 160 + 4 * (i % 8)
    state = 0x9E3779B97F4A7C15 ^ (i + 1)
    micros = []
    for _ in range(points - 1):
        state = (state * 6364136223846793005 + 1442695040888963407) & mask
        lon = -141_000_000 + (state >> 11) % 89_000_000
        state = (state * 6364136223846793005 + 1442695040888963407) & mask
        lat = 41_000_000 + (state >> 11) % 43_000_000
        micros += [lon, lat]
    micros += micros[:2]
    if all_points:
        return i + points + sum(micros)
    return i + points + micros[0] + micros[1] + micros[-2] + micros[-1]


NUMERIC = ('gson-numeric', 'simdjson-numeric-interop', 'simdjson-numeric-decode', 'jackson-numeric',
           'fastjson2-numeric', 'fastjson2-numeric-double')
NUMERIC_CHECKSUM = sum(numeric_checksum(i) for i in range(32))
NUMERIC_ALL = ('simdjson-numeric-all', 'fastjson2-numeric-double-all', 'jackson-numeric-all')
NUMERIC_ALL_CHECKSUM = sum(numeric_checksum(i, all_points=True) for i in range(32))
# Workload per engine and its 32-document checksum (JsonComparison and JsonFixture).
WORKLOADS = {
    'json-scalar': (('gson-stream', 'simdjson-typed', 'simdjson-specialized', 'simdjson-static',
                     'simdjson-typed-open', 'simdjson-static-open'), 35984),
    'json-generic': (('gson-tree', 'simdjson-generic-guest', 'simdjson-generic-projected',
                      'simdjson-generic-projected-host', 'simdjson-generic-runtime-plan',
                      'simdjson-generic-static', 'simdjson-generic-java', 'simdjson-generic-interop', 'simdjson-snapshot',
                      'simdjson-generic-prepared', 'simdjson-generic-prepared-borrowed',
                      'simdjson-generic-borrowed', 'simdjson-generic-validate',
                      'simdjson-session-java', 'simdjson-session-truffle', 'simdjson-generic-decode',
                      'gson-stream-lines', 'simdjson-stream-java', 'simdjson-stream-interop',
                      # Benchmark-only competitors (JsonCompetitors; the JSON scoreboard).
                      'jackson-tree', 'jackson-stream', 'fastjson2-tree', 'dsljson-map', 'jsoniter-any',
                      'simdjson-java'), 38219),
    'json-numeric': (NUMERIC, NUMERIC_CHECKSUM),
    'json-numeric-all': (NUMERIC_ALL, NUMERIC_ALL_CHECKSUM),
}
STAGES = ('ingest', 'read-aot', 'interpret', 'peak')
# Borrowed session parses and streams (Task F2) retain nothing to read later: ingest cells only.
INGEST_ONLY = {'simdjson-generic-prepared', 'simdjson-generic-prepared-borrowed',
               'simdjson-typed-open', 'simdjson-static-open',
               'simdjson-generic-borrowed', 'simdjson-generic-validate',
               'simdjson-session-java', 'simdjson-session-truffle', 'simdjson-generic-decode',
               'gson-stream-lines', 'simdjson-stream-java', 'simdjson-stream-interop',
               'jackson-stream', 'simdjson-java', *NUMERIC, *NUMERIC_ALL}
# Only simdjson-java may report missing 256-bit vector species in the portable image.
UNAVAILABLE = set()
for engines, _ in WORKLOADS.values():
    for engine in engines:
        probe = subprocess.run([str(binary), '--available', engine])
        if engine == 'simdjson-java' and probe.returncode == 3:
            UNAVAILABLE.add(engine)
        else:
            probe.check_returncode()
WORKLOADS = {name: (tuple(e for e in engines if e not in UNAVAILABLE), checksum)
             for name, (engines, checksum) in WORKLOADS.items()}
workload_of = {engine: (name, checksum) for name, (engines, checksum) in WORKLOADS.items() for engine in engines}
# Decode-only (P0.3) reads nothing: one per decoded document.
workload_of['simdjson-generic-validate'] = ('json-generic', 32)
workload_of['simdjson-generic-decode'] = ('json-generic', 32)
workload_of['simdjson-numeric-decode'] = ('json-numeric', 32)
jobs = [job for job in itertools.product(workload_of, STAGES, ('time', 'memory'), range(3))
        if job[0] not in INGEST_ONLY or job[1] == 'ingest']
random.Random(20261105).shuffle(jobs)
results = []
for engine, stage, mode, fork in jobs:
    command = [str(binary), engine, stage, mode]
    process = subprocess.run(command, capture_output=True, text=True)
    if process.returncode:
        (output / 'json-comparison-failure.json').write_text(json.dumps({
            'command': command, 'fork': fork, 'returncode': process.returncode,
            'stdout': process.stdout, 'stderr': process.stderr,
        }, indent=2) + '\n')
        process.check_returncode()
    lines = [line for line in process.stdout.splitlines() if line.startswith('{')]
    if len(lines) != 1:
        raise ValueError('Expected one measurement record')
    row = json.loads(lines[0])
    metric = 'ns_per_row' if mode == 'time' else 'allocated_bytes_per_row'
    workload, checksum = workload_of[engine]
    if (row['workload'], row['engine'], row['stage'], row['runtime'], row['checksum'], row['rows']) != (
            workload, engine, stage, 'svm', checksum, 32):
        raise ValueError('Mislabeled fixture')
    if row['guest_compiled'] != (stage == 'peak'):
        raise ValueError('Wrong execution tier')
    samples = row[metric]
    if len(samples) != 3 or any(not math.isfinite(v) or v < 0 or mode == 'time' and v == 0 for v in samples):
        raise ValueError('Invalid samples')
    row['fork'] = fork
    results.append(row)
    # Keep completed fresh-process samples if a later cell fails or the remote runner stops.
    (output / 'json-comparison.partial.json').write_text(json.dumps({
        'schema': 1, 'binary_sha256': binary_sha256,
        'complete': False, 'measurements': results,
    }, indent=2) + '\n')
    print(engine, stage, mode, fork, samples, flush=True)
report = {'schema': 1, 'binary_sha256': binary_sha256,
    'unavailable': sorted(UNAVAILABLE),
    'platform': platform.platform(), 'cpu': Path('/proc/cpuinfo').read_text(), 'measurements': results}
(output / 'json-comparison.json').write_text(json.dumps(report, indent=2) + '\n')
lines = ['# SVM JSON comparison', '',
    'Medians of three fresh-process fork medians; ranges are fork medians. Java heap excludes native memory.']
for workload, (engines, _) in WORKLOADS.items():
    unit = 'record' if workload == 'json-scalar' else 'document'
    lines += ['', f'## {workload}', '',
        f'| Stage | Engine | ns/{unit} (range) | Java bytes/{unit} (range) |', '|---|---|---:|---:|']
    for stage in STAGES:
        for engine in engines:
            cells = []
            for metric in ('ns_per_row', 'allocated_bytes_per_row'):
                values = [statistics.median(r[metric]) for r in results if r['engine'] == engine and r['stage'] == stage and metric in r]
                if not values:
                    break
                cells.append(f'{statistics.median(values):.3f} ({min(values):.3f}–{max(values):.3f})')
            if len(cells) == 2:
                lines.append(f'| {stage} | {engine} | ' + ' | '.join(cells) + ' |')
(output / 'json-comparison.md').write_text('\n'.join(lines) + '\n')
