"""Pair exact-output controls and stream chunk sizes on a single pinned SVM worker.

Use --latency for separate p50/p95/p99 times (ns) including timer overhead and GC.
One observation covers one document, or one complete 32-document NDJSON buffer.
GNU time reports peak RSS of the entire process including startup, setup and warmup.

Run :json_io_pair, or invoke this script with a candidate and optional baseline image.
For an older release, use --inputs before the image paths. Build its benchmark with the same
fixtures, omitting the direct TapeDecimals control and replacing compact() with a throw.
"scan" takes validated bytes and "write" takes a retained message. "validate-scan" and
"roundtrip" both start with unchecked input. The scanner is a local control with no JSON parser.
"""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import platform
import statistics
import subprocess
import tempfile


def observe(command, latency):
    if latency:
        with tempfile.TemporaryDirectory() as directory:
            rss = Path(directory) / 'rss'
            run = ['/usr/bin/time', '-f', '%M', '-o', rss, *command, '--latency']
            row = json.loads(subprocess.check_output(run, text=True, timeout=180))
            row['max_rss_kib'] = int(rss.read_text())
        docs = 32 if row['fixture'] == 'ndjson' else 1
        if (row['documents_per_observation'] != docs or row['observations'] != 4096
                or not 0 <= row['p50'] <= row['p95'] <= row['p99'] < math.inf
                or row['max_rss_kib'] <= 0):
            raise ValueError(row)
    else:
        row = json.loads(subprocess.check_output(command, text=True, timeout=180))
        for metric in ('ns_per_row', 'heap_bytes_per_row'):
            values = row[metric]
            if len(values) != 5 or any(not math.isfinite(x) or x < 0 for x in values):
                raise ValueError(row)
        if min(row['ns_per_row']) == 0:
            raise ValueError(row)
    return row


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--inputs', action='store_true', help='skip the 0.27+ writer')
parser.add_argument('--latency', action='store_true', help='run latency and process RSS only')
parser.add_argument('--output', type=Path)
parser.add_argument('candidate', type=Path)
parser.add_argument('baseline', nargs='?', type=Path)
args = parser.parse_args()
images = {'candidate': args.candidate.resolve()}
if args.baseline:
    images['baseline'] = args.baseline.resolve()
cpu = min(os.sched_getaffinity(0))
os.sched_setaffinity(0, {cpu})
pairs = [(f'{name}-{size}', ('validate', 'bytes', 'guest', 'guest-reserved'))
         for name in ('latin1', 'utf16') for size in (16, 256, 4096)]
pairs.append(('decimal', ('tape', 'direct', 'jackson')))
if not args.inputs:
    pairs.extend((name, engines) for name in ('mixed', 'numeric')
                 for engines in (('write', 'scan'), ('roundtrip', 'validate-scan')))
# A single feed, a typical TCP payload and a short fragment crossing token boundaries.
pairs.append(('ndjson', ('16384', '1460', '61')))
rows = []
fixtures = {}
for image in images.values():
    subprocess.run([image, '--input-smoke' if args.inputs else '--smoke'], check=True)
for fork in range(3):
    for fixture, engines in pairs:
        jobs = [(engine, role) for engine in engines for role in images
                if not (args.inputs and role == 'baseline' and engine in ('direct', 'guest-reserved'))]
        for engine, role in (reversed(jobs) if fork % 2 else jobs):
            row = observe([images[role], fixture, engine], args.latency)
            label = 'stream-' + engine if fixture == 'ndjson' else engine
            if (row['fixture'], row['engine'], row['rows']) != (fixture, label, 32):
                raise ValueError(row)
            key = row['utf8_bytes'], row['checksum']
            if fixtures.setdefault((fixture, engine == 'validate'), key) != key:
                raise ValueError('different inputs or outputs across paired processes')
            rows.append(dict(row, fork=fork, role=role))
            if args.latency:
                print(role, fixture, label, fork, row['p50'], row['p95'], row['p99'], 'ns/op',
                      row['max_rss_kib'], 'peak KiB', flush=True)
            else:
                print(role, fixture, label, fork, statistics.median(row['ns_per_row']), 'ns/doc',
                      statistics.median(row['heap_bytes_per_row']), 'heap B/doc', flush=True)

report = {
    'hostname': platform.node(), 'platform': platform.platform(), 'cpu': cpu,
    'binary_sha256': {role: hashlib.sha256(image.read_bytes()).hexdigest()
                      for role, image in images.items()},
    'source_sha256': {name: hashlib.sha256(Path(__file__).with_name(name).read_bytes()).hexdigest()
                      for name in ('JsonFixture.java', 'JsonIoComparison.java', 'JsonIoInput.java')},
    'mode': 'latency' if args.latency else 'throughput', 'measurements': rows,
}
filename = 'json-io-latency.json' if args.latency else 'json-io-pair.json'
output = args.output or Path(os.environ.get('TEST_UNDECLARED_OUTPUTS_DIR', '.')) / filename
output.parent.mkdir(parents=True, exist_ok=True)
output.write_text(json.dumps(report, indent=2) + '\n')
