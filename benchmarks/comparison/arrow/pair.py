#!/usr/bin/env python3
"""Run fresh paired Native Image consumers over the same one-batch IPC stream."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import statistics
import subprocess
import tempfile
import time


STAGES = ('decode', 'scan', 'encode')
HEAP = '-Xmx256m'
EOS = b'\xff' * 4 + b'\0' * 4


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def host():
    info = dict(platform=platform.platform(), host=platform.node(), arch=platform.machine())
    if platform.system() == 'Linux':
        cpu = min(os.sched_getaffinity(0))
        os.sched_setaffinity(0, {cpu})
        info.update(cpu=cpu, cpuinfo=Path('/proc/cpuinfo').read_text().split('\n\n')[0])
    elif platform.system() == 'Darwin':
        brand = subprocess.check_output(['sysctl', '-n', 'machdep.cpu.brand_string'], text=True)
        info.update(cpu=None, cpuinfo=brand.strip())
    else:
        raise RuntimeError('Requires Linux with GNU time or macOS')
    return info


def run(command, timed=False):
    if timed:
        options = ['-l'] if platform.system() == 'Darwin' else ['-f', 'rss-kib=%M']
        command = ['/usr/bin/time', *options, *command]
    process = subprocess.run(command, capture_output=True, text=True, timeout=180,
                             env=dict(os.environ, LC_ALL='C'))
    if process.returncode:
        raise RuntimeError(f'{command} failed: {process.stdout}\n{process.stderr}')
    if not timed:
        return process.stdout, None
    return process.stdout, peak_bytes(platform.system(), process.stderr)


def peak_bytes(system, stderr):
    if system == 'Darwin':
        values = re.findall(r'^\s*(\d+)\s+maximum resident set size\s*$', stderr, re.M)
        unit = 1
    else:
        values = re.findall(r'^rss-kib=(\d+)$', stderr, re.M)
        unit = 1024
    if len(values) != 1 or int(values[0]) <= 0:
        raise ValueError(f'Missing peak RSS: {stderr}')
    return unit * int(values[0])


def observe(images, engine, stage, rows, source, out, iterations=0, validation="full"):
    if stage == 'encode':
        out.unlink(missing_ok=True)
    stdout, rss = run([images[engine], HEAP, stage, str(rows), source, str(iterations), out, validation],
                      timed=iterations > 0)
    record = json.loads(stdout)
    if (record['engine'] != engine or record['stage'] != stage or record['rows'] != rows
            or record['input_bytes'] != source.stat().st_size or record['iterations'] != iterations
            or not isinstance(record['checksum'], int)):
        raise ValueError(record)
    for metric, minimum in [('elapsed_ns', 1), ('heap_bytes', 0)]:
        values = record[metric]
        if (len(values) != (5 if iterations else 0)
                or not all(isinstance(x, int) and x >= minimum for x in values)):
            raise ValueError(record)
    if stage == 'encode':
        data = out.read_bytes()
        if len(data) != record['output_bytes'] or not data.endswith(EOS):
            raise ValueError('Incomplete output stream')
        record['output_sha256'] = hashlib.sha256(data).hexdigest()
    elif record['output_bytes'] != 0:
        raise ValueError(record)
    if iterations:
        ns = statistics.median(record['elapsed_ns']) / iterations
        record.update(peak_rss_bytes=rss, ns_per_stream=ns, ns_per_row=ns / rows,
                      heap_bytes_per_row=statistics.median(record['heap_bytes']) / iterations / rows)
    return record


def check(images, rows, source, out, validation="full"):
    """Cross-read each writer's actual bytes. Legal padding can differ between writers."""
    expected = {}
    for stage in ('decode', 'scan'):
        values = {observe(images, engine, stage, rows, source, out, validation=validation)['checksum']
                  for engine in images}
        if len(values) != 1:
            raise ValueError(f'Different {stage} checksums on the input fixture')
        expected[stage] = values.pop()
    hashes = {}
    for producer in images:
        hashes[producer] = observe(images, producer, 'encode', rows, source, out, validation=validation)['output_sha256']
        for consumer in images:
            decoded = observe(images, consumer, 'scan', rows, out, out, validation=validation)
            if decoded['checksum'] != expected['scan']:
                raise ValueError(f'{producer} output differs when read by {consumer}')
    return expected, hashes


def summarize(pairs):
    summary = {}
    for metric in ('ns_per_stream', 'ns_per_row', 'peak_rss_bytes', 'heap_bytes_per_row'):
        values = {engine: [pair[engine][metric] for pair in pairs] for engine in ('td', 'stock')}
        result = {engine: statistics.median(samples) for engine, samples in values.items()}
        if min(values['stock']) > 0:
            ratios = [td / stock for td, stock in zip(values['td'], values['stock'])]
            result.update(median_td_over_stock=statistics.median(ratios),
                          ratio_range=[min(ratios), max(ratios)])
        summary[metric] = result
    return summary


def compare(args, images, directory, fixture, rows):
    source = directory / 'input.arrow'
    out = directory / 'output.arrow'
    run([images['stock'], HEAP, 'generate', fixture, str(rows), source])
    initial = digest(source)
    expected, hashes = check(images, rows, source, out, args.stock_validation)
    result = dict(fixture=fixture, rows=rows, input_sha256=initial, input_bytes=source.stat().st_size,
                  checksums=expected, output_sha256=hashes, stages={})
    print(fixture, rows, 'cross-read passed', flush=True)
    if args.smoke:
        return result
    iterations = min(1024, max(2, (2 << 20) // source.stat().st_size))
    for stage_index, stage in enumerate(STAGES):
        pairs = []
        for fork in range(args.forks):
            order = list(images)
            if (fork + stage_index) % 2:
                order.reverse()
            pair = dict(fork=fork, order=order)
            for engine in order:
                row = observe(images, engine, stage, rows, source, out, iterations, args.stock_validation)
                if stage == 'encode':
                    if row['output_sha256'] != hashes[engine]:
                        raise ValueError('Timed result differs from the cross-checked stream')
                elif row['checksum'] != expected[stage]:
                    raise ValueError('Timed checksum differs from the cross-checked result')
                pair[engine] = row
            pairs.append(pair)
        summary = summarize(pairs)
        result['stages'][stage] = dict(pairs=pairs, summary=summary)
        print(fixture, rows, stage, 'td/stock median ratios',
              *(f"{key}={summary[key]['median_td_over_stock']:.3f}"
                for key in ('ns_per_stream', 'peak_rss_bytes')), flush=True)
    if digest(source) != initial:
        raise ValueError('Input changed during measurements')
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('td', type=Path)
    parser.add_argument('stock', type=Path)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--forks', type=int, default=5)
    parser.add_argument('--rows', type=int, nargs='+', default=[32, 1024, 65536])
    parser.add_argument('--fixtures', choices=['ascii', 'mixed', 'long', 'varied'], nargs='+', default=['mixed'])
    parser.add_argument('--smoke', action='store_true', help='cross-check streams without timing')
    parser.add_argument('--stock-validation', choices=['full', 'default'], default='full',
                        help='Use Arrow Java batch validation or its default reader settings')
    parser.add_argument('--revision', default=os.environ.get('TRUFFLEDATA_BENCH_REVISION', 'unknown'))
    args = parser.parse_args()
    if args.forks < 3 or not all(1 <= count <= 65536 for count in args.rows):
        parser.error('Use three or more pairs and 1–65536 rows')
    images = {engine: getattr(args, engine).resolve() for engine in ('td', 'stock')}
    sources = Path(__file__).parent
    report = dict(schema='arrow-pair-1', environment={} if args.smoke else host(), heap=HEAP, source=args.revision,
                  started_unix=time.time(), load=os.getloadavg(), smoke=args.smoke,
                  binary_sha256={name: digest(binary) for name, binary in images.items()},
                  harness_sha256={file: digest(sources / file)
                                  for file in ('ArrowLabels.java', 'Bench.java', 'Stock.java', 'Td.java', 'pair.py',
                                               'BUILD.bazel', 'META-INF/native-image/dev.elide/'
                                               'arrow-stock/reflect-config.json')},
                  stock_validation=args.stock_validation, results=[])
    with tempfile.TemporaryDirectory() as directory:
        for fixture in args.fixtures:
            for rows in args.rows:
                result = compare(args, images, Path(directory), fixture, rows)
                report['results'].append(result)
    report.update(finished_unix=time.time(), load_after=os.getloadavg())
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2) + '\n')


if __name__ == '__main__':
    main()
