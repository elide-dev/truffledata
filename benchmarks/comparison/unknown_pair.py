"""Compare two unknown_jvm launchers or two unknown-comparison images built with the same harness.

Run python3 benchmarks/comparison/unknown_pair.py BASELINE CANDIDATE --output unknown-pair.json.
Keep each JVM launcher with its runfiles. Each batch decodes four distinct google.protobuf.Type
messages. Each large message adds 64 KiB in one field or two interleaved 32 KiB fields. The
counter measures allocated Java heap bytes on the decoding thread, excluding retained size and RSS.
"""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import platform
from statistics import median
import subprocess


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('baseline', type=Path)
parser.add_argument('candidate', type=Path)
parser.add_argument('--output', type=Path, default=Path('unknown-pair.json'))
parser.add_argument('--forks', type=int, default=3)
args = parser.parse_args()
if args.forks < 1:
    parser.error('--forks must be positive')
launchers = {'baseline': args.baseline.resolve(), 'candidate': args.candidate.resolve()}
cpu = None
if hasattr(os, 'sched_getaffinity'):
    cpu = min(os.sched_getaffinity(0))
    os.sched_setaffinity(0, {cpu})
fixtures = {
    # Input bytes, checksum of re-encoded messages, fixed batches per window.
    'ordinary': (116, 1638199744, 4096),
    '64k': (262280, 1633508928, 64),
    'interleaved': (262300, -1511705664, 64),
}
metrics = ('ns_per_batch', 'heap_bytes_per_batch')
runtime = None
rows = []
for fixture, expected in fixtures.items():
    for engine in ('stock', 'row', 'slab'):
        samples = {role: [[], []] for role in launchers}
        for fork in range(args.forks):
            for role in (reversed(launchers) if fork % 2 else launchers):
                row = json.loads(subprocess.check_output(
                    [launchers[role], engine, fixture], text=True, timeout=120))
                runtime = runtime or row['runtime']
                if (runtime not in ('svm', 'jvm')
                        or (row['runtime'], row['engine'], row['fixture'], row['rows'])
                        != (runtime, engine, fixture, 4)
                        or (row['input_bytes_per_batch'], row['checksum'], row['batches']) != expected):
                    raise ValueError(row)
                for metric, values in zip(metrics, samples[role]):
                    windows = row[metric]
                    if len(windows) != 7 or not all(0 < v < math.inf for v in windows):
                        raise ValueError(row)
                    values.append(median(windows) / row['rows'])
                rows.append(dict(row, role=role, fork=fork))
        for role, (times, heaps) in samples.items():
            print(runtime, fixture, engine, role, f'{median(times):.1f} ns/message',
                  f'{median(heaps):.1f} heap B/message', flush=True)

report = {
    'hostname': platform.node(), 'platform': platform.platform(), 'cpu': cpu,
    'launcher_sha256': {role: hashlib.sha256(path.read_bytes()).hexdigest()
                        for role, path in launchers.items()},
    'measurements': rows,
}
args.output.parent.mkdir(parents=True, exist_ok=True)
args.output.write_text(json.dumps(report, indent=2) + '\n')
