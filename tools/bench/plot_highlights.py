r"""Render paired Native Image comparisons from the fixed-work harnesses.

  python3 tools/bench/plot_highlights.py benchmarks/results/close-248-20261229 \
    docs/images/myna-0.31.0 --measured 2026-12-29 --label 'Myna 0.31.0'

Each platform has separate protobuf, json and http captures. Validate the full
process stream and recompute every score before choosing the displayed rows.
"""
import argparse
import calendar
import csv
import datetime
import gzip
import json
import math
import os
from pathlib import Path

from cards import Card, Panel, Row, render
from fixed_work import Case, METRICS, matrix, summarize


PLATFORMS = {'linux-amd64': 'Linux amd64', 'macos-arm64': 'macOS arm64'}
CASES = {c.name: c for c in matrix()}
LABELS = {
    'stock': 'protobuf-java', 'httparse': 'httparse', 'generated-owned': 'Runtime',
    'simdjson-generic-runtime-plan': 'Runtime',
    'gson-tree': 'Gson tree', 'jackson-tree': 'Jackson tree', 'fastjson2-tree': 'fastjson2 tree',
    'dsljson-map': 'DSL-JSON map', 'jsoniter-any': 'jsoniter Any', 'jackson-stream': 'Jackson stream',
    'simdjson-java': 'simdjson-java',
}
FOOTER = ('Bars show process medians. Whiskers span the observed range. Badges use median paired ratios. '
          'Peak RSS includes startup and warmup.')


def validate(manifest, records, summary):
    """Replay the harness order to reject a missing, duplicated or mismatched process."""
    forks = manifest['forks']
    if manifest['smoke'] or forks < 4 or forks % 2:
        raise ValueError('Expected an even number of scored forks, at least four')
    samples = iter(records)
    groups = {}
    for meta in manifest['cases']:
        case = Case(**meta)
        expected = CASES[case.name]
        if (case.name in groups or case.suite != expected.suite or tuple(case.args) != expected.args
                or case.checksum != expected.checksum or case.iterations <= 0):
            raise ValueError(f'Unexpected workload definition for {case.name}')
        rounds = []
        for fork in range(forks):
            row = {}
            for engine in case.order(fork):
                s = next(samples, None)
                if (engine in row or not s or (s['suite'], s['group'], s['fork'], s['engine'])
                        != (case.suite, case.name, fork, engine)):
                    raise ValueError(f'Expected {case.name}/{fork}/{engine}')
                case.validate(s, engine, case.iterations)
                if (any(not math.isfinite(s[k]) or s[k] <= 0 for k in METRICS)
                        or s['ns_per_item'] != s['elapsed_ns'] / s['count']
                        or s['instructions_per_item'] != s['instructions'] / s['count']):
                    raise ValueError(f'Invalid counters for {case.name}/{fork}/{engine}')
                row[engine] = s
            rounds.append(row)
        if summarize(case, rounds) != summary[case.name]:
            raise ValueError(f'Summary disagrees with raw samples for {case.name}')
        groups[case.name] = rounds
    if next(samples, None) is not None or groups.keys() != summary.keys():
        raise ValueError('Unexpected samples or groups')
    return groups


def badge(metric, score):
    ratio = score['td_over_rival']
    low, high = score['paired_range']
    tone = 'good' if high < 1 else 'bad' if low > 1 else 'neutral'
    if metric == 'ns_per_item':
        factor = f'{max(ratio, 1 / ratio):.2f}'
        if factor == '1.00':
            return '1.00× time', 'neutral'
        return factor + ('× faster' if ratio < 1 else '× slower'), tone
    change = f'{abs(1 - ratio):.1%}'
    if change == '0.0%':
        return '0.0% difference', 'neutral'
    if metric == 'peak_rss_kib':
        return change + (' lower' if ratio < 1 else ' higher') + ' peak RSS', tone
    return change + (' fewer' if ratio < 1 else ' more') + ' instructions', tone


def bar(values, label, ours, metric, median):
    scale = 1024 if metric == 'peak_rss_kib' else 1
    mid = median / scale
    digits = 2 if scale > 1 or mid < 100 else 1 if mid < 1000 and metric == 'ns_per_item' else 0
    return Row(label, mid, min(values) / scale, max(values) / scale, ours, f'{mid:,.{digits}f}')


class Capture:
    def __init__(self, path):
        self.manifest = json.loads((path / 'manifest.json').read_text())
        if not (path / 'complete.json').is_file():
            raise ValueError(f'Incomplete capture in {path}')
        with gzip.open(path / 'summary.json.gz') as stream:
            self.summary = json.load(stream)
        with gzip.open(path / 'samples.jsonl.gz') as stream:
            self.groups = validate(self.manifest, map(json.loads, stream), self.summary)
        self.measurements = []

    def panels(self, group, title, engine, label, item):
        # The fastest measured original control by median elapsed time stays
        # fixed for all three metrics. Exclude any same-reader revision pairs.
        controls = self.summary[group][engine]
        rivals = [name for name in CASES[group].rivals if name in controls]
        rival = min(rivals, key=lambda name: controls[name]['ns_per_item']['rival'])
        rounds = self.groups[group]
        panels = []
        for metric, name, unit in (
            ('ns_per_item', 'Time', 'ns per ' + item),
            ('instructions_per_item', 'Instructions', 'instructions per ' + item),
            ('peak_rss_kib', 'Peak RSS', 'MiB per process'),
        ):
            score = controls[rival][metric]
            rows = [bar([r[engine][metric] for r in rounds], label, True, metric, score['td']),
                    bar([r[rival][metric] for r in rounds], LABELS[rival], group.endswith('-plan-open'),
                        metric, score['rival'])]
            chip = badge(metric, score)
            panels.append(Panel(f'{title} · {name}' if title else name, unit, rows, chip=chip))
            self.measurements.append(dict(
                revision=self.manifest['revision'], workload=group, metric=metric, paired_forks=len(rounds),
                reader=engine, control=rival, reader_median=score['td'], control_median=score['rival'],
                paired_median_ratio=score['td_over_rival'], paired_min=score['paired_range'][0],
                paired_max=score['paired_range'][1], display=chip[0]))
        return panels


def cards(pb, http, js, http_reader='batch'):
    yield pb, Card(
        'protobuf', 'Protobuf', 'Decoding 4 KiB of UTF-8',
        'Read a google.protobuf.Type message from resident input and consume the result through typed getters. '
        'Both implementations make one host call per message.',
        pb.panels('text-ascii-4096-resident', 'ASCII', 'generated-host', 'TruffleData', 'message') +
        pb.panels('text-utf8-4096-resident', 'Repeated text', 'generated-host', 'TruffleData', 'message') +
        pb.panels('text-varied-4096-resident', 'Varied text', 'generated-host', 'TruffleData', 'message'),
        ['Repeated text uses an eight-byte block. Varied Unicode exercises the general decoder. '
         'The generated reader uses a schema-specific contract.', FOOTER], columns=3)
    http_note = ('TruffleData resumes parsing. The httparse driver starts again on each longer prefix. '
                 'Both receive the same bytes in the same sequence.')
    if http_reader == 'buffered':
        http_note = ('TruffleData resumes parsing with a borrowed index. The httparse driver reparses each '
                     'prefix and builds an owned index on completion.')
    yield http, Card(
        'http', 'HTTP/1', 'The cost of parsing a fragmented response',
        'Parse the same 1,821-byte response head in one piece or in progressively smaller chunks. '
        'The measurement excludes networking and body processing.',
        http.panels('large-1821', 'Intact head', http_reader, 'TruffleData', 'response head') +
        http.panels('large-32', '32-byte chunks', http_reader, 'TruffleData', 'response head') +
        http.panels('large-8', '8-byte chunks', http_reader, 'TruffleData', 'response head'),
        [http_note, FOOTER], columns=3)
    host = 'simdjson-generic-projected-host'
    rows = js.panels('json-generic-ingest', 'Ingest and read', 'simdjson-generic-projected', 'TD projection', 'document')
    if host in js.summary['json-generic-peak']:
        rows += js.panels('json-generic-peak', 'Retained · host', host, 'TD host', 'document')
    rows += js.panels('json-generic-peak', 'Retained · guest', 'simdjson-generic-projected', 'TD guest', 'document')
    yield js, Card(
        'json', 'JSON', 'JSON projection at ingest and on repeated reads',
        'Compare a typed projection with the fastest measured external reader by median time for each workload. '
        'Each row uses the same rival for all three metrics.', rows,
        ['Ingest includes parsing. Retained reads use the same documents and fields. '
         'The host reads once per document. The guest specializes field reads in compiled code.', FOOTER], columns=3)
    yield pb, Card(
        'planning', 'TruffleData plans', 'Moving plan construction to build time',
        'Open a TruffleData plan, then decode and read one record. Compare a generated plan with '
        'a plan constructed at runtime for the same schema.',
        pb.panels('full-plan-open', 'Protobuf', 'generated-static', 'Build-time', 'operation') +
        js.panels('json-generic-plan-open', 'JSON', 'simdjson-generic-static', 'Build-time', 'operation'),
        ['Protobuf uses a full google.protobuf.Type message. JSON uses one mixed document with a warm guest reader. '
         'Build-time generation occurs before measurement.', FOOTER], columns=3)


def http_updates(root):
    """A separate HTTP campaign must use one reader and revision across both hosts."""
    if root is None:
        return {}
    captures = {platform: Capture(root / platform / 'http') for platform in PLATFORMS}
    campaigns = set()
    for capture in captures.values():
        for group in ('large-1821', 'large-32', 'large-8'):
            candidates = capture.summary.get(group, {})
            reader = 'buffered' if 'buffered' in candidates else 'batch'
            if 'httparse' not in candidates.get(reader, {}):
                raise ValueError(f'Missing {reader} and httparse comparison for {group}')
            campaigns.add((capture.manifest['revision'], capture.manifest['forks'], reader))
    if len(campaigns) != 1:
        raise ValueError('Inconsistent HTTP revision, fork count or reader')
    _, _, reader = campaigns.pop()
    return {platform: (capture, reader) for platform, capture in captures.items()}


def render_platform(results, output, platform, measured, label, http_update=None):
    base = results / platform
    http, reader = http_update or (Capture(base / 'http'), 'batch')
    captures = [Capture(base / 'protobuf'), http, Capture(base / 'json')]
    manifests = [capture.manifest for capture in captures]
    primary = manifests if http_update is None else (manifests[0], manifests[2])
    cpu_key = 'model name' if platform == 'linux-amd64' else 'machdep.cpu.brand_string'
    models = [line.split(':', 1)[1].strip() for m in manifests
              for line in m['cpuinfo'].splitlines() if line.startswith(cpu_key)]
    if (len(models) != len(manifests) or len(set(models)) != 1
            or len({(m['hostname'], m.get('cpu')) for m in manifests}) != 1
            or len({(m['revision'], m['forks']) for m in primary}) != 1):
        raise ValueError(f'Inconsistent platform, CPU, host, revision or fork count for {platform}')
    folder = output / platform
    folder.mkdir(parents=True, exist_ok=True)
    for capture, card in cards(*captures, http_reader=reader):
        card.eyebrow += '   /   ' + PLATFORMS[platform]
        card.source = (f'Native Image  ·  {label}  ·  {PLATFORMS[platform]}  ·  {models[0]}  ·  '
                       f'{capture.manifest["forks"]} paired forks per case  ·  {measured}')
        for theme in ('light', 'dark'):
            (folder / f'{card.slug}-{theme}.svg').write_text(render(card, theme))
    with (folder / 'measurements.tsv').open('w') as stream:
        writer = csv.DictWriter(stream, fieldnames=captures[0].measurements[0], delimiter='\t', lineterminator='\n')
        writer.writeheader()
        for capture in captures:
            writer.writerows(capture.measurements)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('results', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--http-results', type=Path, help='Separate results root with <platform>/http captures')
    parser.add_argument('--measured', required=True, type=datetime.date.fromisoformat)
    parser.add_argument('--label', required=True)
    args = parser.parse_args()
    os.environ['SOURCE_DATE_EPOCH'] = str(calendar.timegm(args.measured.timetuple()))
    updates = http_updates(args.http_results)
    for platform in PLATFORMS:
        render_platform(args.results, args.output, platform, args.measured, args.label, updates.get(platform))
