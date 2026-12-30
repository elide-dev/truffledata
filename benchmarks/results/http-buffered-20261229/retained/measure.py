"""Run inside a separate prepared benchmarks/http tree after build-held.sh."""
import csv
import hashlib
import json
import os
from pathlib import Path
import statistics
import subprocess
import sys

os.environ.pop('TD_HELD_SMAPS', None)
os.environ.pop('TD_HELD_TIMING', None)
os.sched_setaffinity(0, {12})
image = Path('held-image')
wire = Path('inputs/large-1821')


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


hashes = {str(p): digest(p) for p in (wire, image, Path('target/release/held'))}
assert hashes[str(wire)] == '7d322552312f1a8594012ab5ef11daa4b3b67c1dd67ce1bd92fece5628892052'
table = subprocess.check_output(['target/release/held'], text=True)
Path('allocated.tsv').write_text(table)
rows = list(csv.reader(table.splitlines(), delimiter='\t'))
assert len(rows) == 109
expected = {(r[0], int(r[3])): r for r in rows[1:] if r[1] == '65' and r[4] == '4096'}
print('fork\tstep\treader\tpeak_rss_kib\theld_rss_kib\theld_anon_kib\tparse_ns\tparse_verify_ns')
readers = ('td-owning', 'td-detached', 'httparse-u16', 'td-packed')
for step in (1821, 32, 8):
    values = {name: [] for name in readers}
    for fork in range(8):
        shift = fork // 2
        order = readers[shift:] + readers[:shift]
        for reader in (order[::-1] if fork % 2 else order):
            row = subprocess.run(['/usr/bin/time', '-f', '%M', './held-image', reader, str(step)],
                                 env=dict(os.environ, TD_HELD_TIMING='1'),
                                 capture_output=True, text=True, check=True, timeout=90)
            assert row.stdout.rstrip().split('\t') == expected[reader, step]
            tag, parsed, verified, peak = row.stderr.split()
            assert tag == 'elapsed' and int(verified) > int(parsed) > 0
            rss = int(peak)
            assert rss > 0
            values[reader].append(rss)
            sample = subprocess.run(['./held-image', reader, str(step)], capture_output=True,
                                    env=dict(os.environ, TD_HELD_SMAPS='1'), text=True, check=True, timeout=90)
            assert sample.stdout == row.stdout
            name, held, anon = sample.stderr.split()
            assert name == 'snapshot' and int(held) >= int(anon) > 0
            print(f'{fork}\t{step}\t{reader}\t{rss}\t{held}\t{anon}\t{parsed}\t{verified}', flush=True)
    print(step, {k: statistics.median(v) for k, v in values.items()}, file=sys.stderr)
assert {p: digest(Path(p)) for p in hashes} == hashes
Path('hashes.json').write_text(json.dumps(hashes, indent=2) + '\n')
