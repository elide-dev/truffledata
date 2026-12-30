#!/usr/bin/env python3
"""Diagnostic-only HTTP Native Image residency snapshots on Linux.

  python3 -B probe.py --http-dir benchmarks/http --cpu 12 --pairs 8 --iterations 1000 > rss.json

Requires already prepared and cross-checked HTTP/1 fixtures. Each child pauses
at the same FIFOs used by the fixed-work profiling harness. Nothing is sampled
inside the loop. The JSON contains aggregates only, no mapping addresses, paths,
command lines, environment strings, process identifiers or raw process output.
"""
import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import re
import select
import statistics
import subprocess
import sys
import tempfile
import time

LENGTHS = {'large': 1821, 'response': 106, 'get': 60, 'post': 212, 'headers': 1817, 'cookie': 4145}
CASES = {f'{kind}-{step}': length for kind, length in LENGTHS.items() for step in (length, 32, 8)}
ENGINES = ('buffered', 'httparse')
TIMES = (('after_warmup', b'enable\n'), ('after_loop', b'disable\n'))
HEADER = re.compile(r'^[0-9a-f]+-[0-9a-f]+\s+(\S+)\s+[0-9a-f]+\s+([0-9a-f]+):([0-9a-f]+)\s+(\d+)\s*(.*)$')
SMAPS = re.compile(r'^(Rss|Pss|Anonymous|Private_Clean|Private_Dirty|Shared_Clean|Shared_Dirty|Swap|AnonHugePages):\s+(\d+) kB$')
STATUS = re.compile(r'^(VmHWM|VmRSS|RssAnon|RssFile|RssShmem|VmPTE|VmStk|VmSwap|HugetlbPages):\s+(\d+) kB$')
SPECIAL = {'[vdso]', '[vvar]', '[vvar_vclock]', '[vsyscall]', '[vectors]', '[sigpage]'}


def sha(path):
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def hashes(image, folder, cases):
    result = {'probe': sha(Path(__file__)), 'image': sha(image), 'inputs': {}}
    for case in cases:
        source = folder / 'inputs' / case
        if source.stat().st_size != CASES[case]:
            raise ValueError(f'Unexpected fixture length for {case}')
        result['inputs'][case] = sha(source)
    for kind in LENGTHS:
        same_head = {v for k, v in result['inputs'].items() if k.startswith(kind + '-')}
        if len(same_head) > 1:
            raise ValueError(f'Fragmented fixtures do not match the {kind} head')
    return result


def category(match, target):
    perms, major, minor, inode, name = match.groups()
    if name in SPECIAL:
        return 'kernel_special'
    if name == '[heap]':
        return 'heap'
    if name.startswith(('[stack]', '[stack:')):
        return 'stack'
    if (int(major, 16), int(minor, 16), int(inode)) == target:
        return 'image_exec' if 'x' in perms else 'image_rw' if 'w' in perms else 'image_ro'
    if int(inode) and not name.startswith('[anon'):
        return 'file_exec' if 'x' in perms else 'file_private' if 'p' in perms else 'file_shared'
    return 'anon_exec' if 'x' in perms else 'anon_private' if 'p' in perms else 'anon_shared'


def smaps(lines, target):
    """Aggregate the same mm's RSS by mutually exclusive mapping class."""
    buckets = {}
    current = None
    for line in lines:
        header = HEADER.match(line)
        if header:
            current = buckets.setdefault(category(header, target), Counter())
        elif current is not None:
            field = SMAPS.match(line)
            if field:
                current[field[1]] += int(field[2])
    if 'image_exec' not in buckets or 'stack' not in buckets:
        raise ValueError('Missing main image or stack in child smaps')
    totals = Counter()
    for values in buckets.values():
        if 'Rss' not in values or values['Rss'] != sum(values[k] for k in
                ('Private_Clean', 'Private_Dirty', 'Shared_Clean', 'Shared_Dirty')):
            raise ValueError('Incomplete smaps or inconsistent page accounting')
        totals.update(values)
    # These are intersecting views, not further additions to the RSS buckets.
    for prefix, keys in [('file', ('image_', 'file_')), ('exec', ('image_exec', 'file_exec', 'anon_exec'))]:
        selected = [v for name, v in buckets.items() if name.startswith(keys)]
        totals[prefix + '_rss'] = sum(v['Rss'] for v in selected)
        totals[prefix + '_private'] = sum(v['Private_Clean'] + v['Private_Dirty'] for v in selected)
        totals[prefix + '_anonymous'] = sum(v['Anonymous'] for v in selected)
    return dict(smaps=dict(totals), rss_by_mapping={k: v['Rss'] for k, v in buckets.items()},
                private_by_mapping={k: v['Private_Clean'] + v['Private_Dirty'] for k, v in buckets.items()})


def snapshot(pid, target):
    proc = Path('/proc') / str(pid)
    with (proc / 'smaps').open(errors='replace') as stream:
        result = smaps(stream, target)
    with (proc / 'status').open(errors='replace') as stream:
        status = {m[1]: int(m[2]) for line in stream if (m := STATUS.match(line))}
    if not {'VmRSS', 'VmHWM', 'RssAnon', 'RssFile', 'RssShmem', 'VmPTE'} <= status.keys():
        raise ValueError('Missing Linux child memory counters')
    return dict(status=status, **result)


def reap(child, timeout):
    # Only a single, bounded JSON line goes to stdout. wait4 preserves the
    # lifetime high-water mark otherwise discarded by Popen.wait().
    deadline = time.monotonic() + timeout
    while True:
        pid, status, usage = os.wait4(child.pid, os.WNOHANG)
        if pid:
            child.returncode = os.waitstatus_to_exitcode(status)
            if child.returncode:
                raise RuntimeError(f'Child failed with code {child.returncode}')
            return usage.ru_maxrss
        if time.monotonic() >= deadline:
            raise RuntimeError('Child failed to exit after final handshake')
        time.sleep(.001)


def replay(folder, image, case, engine, count, timeout):
    stat = image.stat()
    target = os.major(stat.st_dev), os.minor(stat.st_dev), stat.st_ino
    result = {}
    with tempfile.TemporaryDirectory(prefix='td-http-') as tmp:
        ctl, ack = (Path(tmp) / name for name in ('ctl', 'ack'))
        os.mkfifo(ctl, 0o600)
        os.mkfifo(ack, 0o600)
        env = dict(LC_ALL='C', PATH='/usr/bin:/bin', TD_PERF_DIR=tmp)
        with ctl.open('r+b', buffering=0) as control, ack.open('r+b', buffering=0) as reply:
            with subprocess.Popen([str(image), case, engine, str(count)], cwd=folder, env=env,
                                  stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                  stderr=subprocess.DEVNULL) as child:
                try:
                    for stage, message in TIMES:
                        ready, _, _ = select.select([control, child.stdout], [], [], timeout)
                        if control not in ready or control.read(32) != message:
                            raise RuntimeError(f'Missing {stage} handshake for {case}/{engine}')
                        result[stage] = snapshot(child.pid, target)
                        reply.write(b'ack\n')
                    result['wait4_peak'] = reap(child, timeout)
                    record = json.loads(child.stdout.read(4096))
                    if (record.get('case') != case or record.get('engine') != engine
                            or record.get('count') != count or record.get('checksum') != 0
                            or type(record.get('elapsed_ns')) is not int or record['elapsed_ns'] <= 0):
                        raise ValueError(f'Unexpected replay output for {case}/{engine}')
                    result['checksum'] = record['checksum']
                finally:
                    if child.returncode is None:
                        child.kill()
                        child.wait()
    return result


def flatten(row):
    out = {'wait4_peak': row['wait4_peak']}
    for stage, _ in TIMES:
        for section, fields in row[stage].items():
            for key, value in fields.items():
                out[f'{stage}.{section}.{key}'] = value
    return out


def summarize(pairs):
    flat = [(flatten(pair['buffered']), flatten(pair['httparse'])) for pair in pairs]
    keys = sorted({key for pair in flat for sample in pair for key in sample})
    result = {}
    for key in keys:
        a, b = zip(*[(x.get(key, 0), y.get(key, 0)) for x, y in flat])
        diff = [x - y for x, y in zip(a, b)]
        result[key] = dict(buffered=statistics.median(a), httparse=statistics.median(b),
                           paired_median=statistics.median(diff), min=min(diff), max=max(diff),
                           lower=sum(d < 0 for d in diff), tied=diff.count(0), higher=sum(d > 0 for d in diff))
    return result


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument('--http-dir', type=Path, default=Path('benchmarks/http'))
    p.add_argument('--image', type=Path, help='executable, default <http-dir>/static-only')
    p.add_argument('--cpu', type=int, help='pin the utility and its sequential children to this CPU')
    p.add_argument('--case', action='append', choices=CASES, help='repeatable; default all three large heads')
    p.add_argument('--pairs', type=int, default=8, help='even number of pairs per case')
    p.add_argument('--iterations', type=int, default=1000, help='replays per process, plus 10%% warmup')
    p.add_argument('--timeout', type=int, default=180)
    args = p.parse_args()
    if sys.platform != 'linux':
        p.error('Linux is required')
    if args.pairs < 2 or args.pairs % 2 or not 1 <= args.iterations <= 2147483647 or args.timeout <= 0:
        p.error('Choose an even number of pairs >= 2 and positive count and timeout')
    if args.cpu is not None:
        if args.cpu not in os.sched_getaffinity(0):
            p.error('Selected CPU is unavailable')
        os.sched_setaffinity(0, {args.cpu})
    cases = args.case or ['large-1821', 'large-32', 'large-8']
    if len(set(cases)) != len(cases):
        p.error('Choose distinct cases')
    folder = args.http_dir.resolve()
    image = (args.image or folder / 'static-only').resolve()
    before = hashes(image, folder, cases)
    samples = {}
    for case in cases:
        pairs = []
        for pair in range(args.pairs):
            order = ENGINES if pair % 2 == 0 else ENGINES[::-1]
            row = dict(pair=pair, order=order)
            for engine in order:
                row[engine] = replay(folder, image, case, engine, args.iterations, args.timeout)
            pairs.append(row)
        samples[case] = pairs
    if hashes(image, folder, cases) != before:
        raise ValueError('Image, tool or input changed during replay')
    output = dict(diagnostic_only=True, units='KiB', cpu=args.cpu, page_size_kib=os.sysconf('SC_PAGE_SIZE') // 1024,
                  iterations=args.iterations, warmup=max(1, args.iterations // 10), pairs=args.pairs,
                  sha256=before, difference='buffered minus httparse within each pair',
                  notes=[
                      'rss_by_mapping partitions smaps Rss. Private and Anonymous are overlapping views.',
                      'heap is [heap] only. Unnamed JVM heaps and auxiliary stacks can be anonymous mappings.',
                      'kernel_special is user-mapped kernel pages. VmPTE counts page tables outside RSS.',
                      'Status counters can lag smaps. wait4_peak covers process lifetime including launch and exit.',
                      'The zero HTTP/1 checksum validates protocol only. Corpus parity requires prior --prepare.',
                  ],
                  summary={k: summarize(rows) for k, rows in samples.items()}, samples=samples)
    print(json.dumps(output, separators=(',', ':'), allow_nan=False))


if __name__ == '__main__':
    try:
        main()
    except OSError as exc:
        raise SystemExit(f'Child or procfs operation failed, errno {exc.errno}') from None
    except (ValueError, RuntimeError) as exc:
        raise SystemExit(str(exc)) from None
