#!/usr/bin/env python3
"""Interleave fresh single-CPU RPC image processes, keeping all tail observations."""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import platform
import random
import statistics
import subprocess
import tempfile

ENGINES = [engine + '-' + case for case in ('heap', 'direct', 'heap-unknown', 'direct-unknown', 'write')
           for engine in ('stock', 'td')] + ['js-reply']
METRICS = ('ns', 'heap', 'setup_ns', 'p50', 'p95', 'p99', 'max_rss_kib')
SEED = 20261216


def measure(binary, engine):
    with tempfile.TemporaryDirectory() as directory:
        rss = Path(directory) / 'rss'
        run = subprocess.run(['/usr/bin/time', '-f', '%M', '-o', rss, binary, engine],
                             text=True, stdout=subprocess.PIPE, check=True, timeout=180)
        record = json.loads(run.stdout)
        record['max_rss_kib'] = int(rss.read_text())
    if (record['engine'] != engine or not 0 <= record['p50'] <= record['p95'] <= record['p99']
            or not all(math.isfinite(record[k]) and record[k] >= 0 for k in METRICS)
            or not record['ns'] or not record['max_rss_kib']):
        raise ValueError(f'Invalid RPC observation {record}')
    return record


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('baseline', type=Path, nargs='?', help='optional prior revision')
    parser.add_argument('candidate', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--forks', type=int, default=5)
    args = parser.parse_args()
    if args.forks < 3:
        parser.error('At least three forks are required')
    binaries = {k: getattr(args, k).resolve() for k in ('baseline', 'candidate')
                if getattr(args, k) is not None}
    cpu = min(os.sched_getaffinity(0))
    os.sched_setaffinity(0, {cpu})
    report = dict(source=os.environ.get('TRUFFLEDATA_BENCH_REVISION', 'unrecorded'),
                  seed=SEED, host=platform.uname()._asdict(), cpu=cpu,
                  binary_sha256={k: hashlib.sha256(v.read_bytes()).hexdigest()
                                 for k, v in binaries.items()},
                  load=os.getloadavg(), measurements=[], medians=[])
    rng = random.Random(SEED)
    for fork in range(args.forks):
        for index, engine in enumerate(rng.sample(ENGINES, len(ENGINES))):
            order = list(binaries)
            if (fork + index) % 2:
                order.reverse()
            for label in order:
                record = measure(binaries[label], engine)
                report['measurements'].append(dict(record, binary=label, fork=fork))
    report['load_after'] = os.getloadavg()
    for engine in ENGINES:
        for label in binaries:
            rows = [r for r in report['measurements']
                    if r['binary'] == label and r['engine'] == engine]
            median = {k: statistics.median(r[k] for r in rows) for k in METRICS}
            report['medians'].append(dict(median, engine=engine, binary=label))
            print(engine, label, *(median[k] for k in METRICS))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2) + '\n')


if __name__ == '__main__':
    main()
