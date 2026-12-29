"""Verify the ARM64 protobuf scoreboards and any included raw diagnostics offline."""
import gzip
import hashlib
import io
import json
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
sys.path.insert(0, str(ROOT / 'tools/bench'))
from fixed_work import Case, scoreboard, summarize, winners


def sha(data):
    return hashlib.sha256(data).hexdigest()


def verify_driver(directory, name, digest):
    archive = directory / (name + '.gz')
    if not archive.exists():
        archive = HERE / (name + '.gz')
    data = (gzip.decompress(archive.read_bytes()) if archive.exists()
            else (ROOT / 'tools/bench' / name).read_bytes())
    assert sha(data) == digest, name


def check(directory):
    manifest = json.loads((directory / 'manifest.json').read_bytes())
    assert (directory / 'complete.json').is_file() and not manifest['smoke']
    if '+' in manifest['revision']:
        patch = gzip.decompress((directory / 'source.patch.gz').read_bytes())
        assert sha(patch) == manifest['revision'].split('+')[1]
    for name, digest in manifest['sha256'].items():
        path = Path(name)
        if path.suffix == '.py':
            verify_driver(directory, path.name, digest)
    raw = gzip.decompress((directory / 'samples.jsonl.gz').read_bytes())
    records = iter(map(json.loads, raw.splitlines()))
    summary = {}
    cells = set()
    for group in manifest['cases']:
        case = Case(**group)
        rounds = []
        for fork in range(manifest['forks']):
            scores = {}
            for label in case.order(fork):
                record = next(records)
                assert (record['group'], record['fork'], record['engine']) == (case.name, fork, label)
                image = record['command'][0]
                engine = label.removesuffix('-before')
                assert image in manifest['sha256']
                assert record['command'] == case.command(image, engine, case.iterations)
                case.validate(dict(record, engine=engine), engine, case.iterations)
                assert 0 < record['ns_per_item'] == record['elapsed_ns'] / record['count']
                assert 0 < record['instructions_per_item'] == record['instructions'] / record['count']
                assert 0 < max(record['rss_before_kib'], record['rss_after_kib']) <= record['peak_rss_kib']
                scores[label] = record
                cells.add((case.name, label))
            rounds.append(scores)
        summary[case.name] = summarize(case, rounds)
    assert next(records, None) is None
    assert json.loads(gzip.decompress((directory / 'summary.json.gz').read_bytes())) == summary
    for file, report in [('scoreboard.tsv', scoreboard), ('winners.tsv', winners)]:
        if file == 'winners.tsv' and not (directory / file).exists():
            continue
        output = io.StringIO()
        report(summary, output)
        assert output.getvalue() == (directory / file).read_text()
    for name, driver in [('memory', 'darwin_memory.py'), ('profiles', 'darwin_profile.py')]:
        path = directory / (name + '.json.gz')
        if not path.exists():
            continue
        data = json.loads(gzip.decompress(path.read_bytes()))
        verify_driver(directory, driver, data['harness_sha256'])
        assert data['diagnostic_only'] is True
        assert data['scores_sha256'] == sha(raw)
        if name == 'profiles':
            assert data['revision'] == manifest['revision']
            assert data['hostname'] == manifest['hostname']
            assert cells == {(g, e) for g, d in data['results'].items() for e in d}
            for group, label in cells:
                profile = data['results'][group][label]
                assert profile['jfr_counts']['jdk.NativeMemoryUsagePeak'] > 0
                if (ROOT / 'profiles' / directory.name).is_dir():
                    cell = ROOT / 'profiles' / directory.name / group / label
                    for key, file in [('jfr', 'process.jfr'), ('log', 'record.log'), ('sample', 'sample.txt')]:
                        assert sha((cell / file).read_bytes()) == profile[key + '_sha256']
    print(directory.name, len(raw.splitlines()), 'scores verified')


if __name__ == '__main__':
    if not __debug__:
        raise RuntimeError('Run with assertions enabled')
    for directory in map(Path, sys.argv[1:] or [HERE]):
        manifests = sorted(directory.glob('*/manifest.json'))
        if not manifests:
            raise ValueError(f'No benchmark manifests found under {directory}')
        for manifest in manifests:
            check(manifest.parent)
