#!/usr/bin/env python3
"""Run from the staged root with before/, images/, REVISION and tools/bench/."""
import argparse
from dataclasses import asdict, replace
import os
from pathlib import Path
import platform
import re
import subprocess
import sys
import time

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path.cwd() / 'tools/bench'))
import fixed_work


# Original scored image and fixture hashes from the two archived captures in
# benchmarks/results/{json-248-20261229,myna-0.31.0}/<platform>/<suite>/manifest.json.
BEFORE = {
    'json': '7f1f36c924d33707d3a0a4f696b2cc53c30cb861',
    'protobuf': 'ee3687c9363600cb3457d06d4da6a08fd6ed00fe',
    'http': 'ee3687c9363600cb3457d06d4da6a08fd6ed00fe',
}
BASELINE_SHA256 = {
    'json-comparison-v3': '09995f13088f3b198fb559674267680dd277f6b435fa6a6305f79c1ff1ab748d',
    'truffledata-consumer': 'a909aa97654f681d0128a80049c873547cc3f68b3e4715b5ffbe943a3ee5dba8',
    'static-only': 'a83c9c1ec3ccedebb6d7a1240ef7b3000b3e1494bcf57b5138d99da944b3a681',
    'json-comparison-macos': '94deba477c70edfa611f2a3d41a84b9e60372aedee4bc2b5da28b7e6b112c713',
    'truffledata-consumer-macos': '31aa34fcd9e8a61bc18d4aeaf18fcfc928c0476aa06daae259616a72002c7911',
    'http-4': 'a40c8b2388842fb6a7eb70e29e922faf6a23ef0be0cbc584f37f0b40ca92d546',
    'darwin_counters': 'a0dc10af9d4701dc25bfe70cbb04f9eb94420ed8780cb3b21fc4dc0c6bce144c',
}
LARGE_SHA256 = '7d322552312f1a8594012ab5ef11daa4b3b67c1dd67ce1bd92fece5628892052'
PROJECTED = 'simdjson-generic-projected'
READERS = {
    'json-generic-peak': PROJECTED,
    'json-generic-ingest': PROJECTED,
    **{f'text-{text}-resident': 'generated-host' for text in
       ('ascii-16', 'ascii-256', 'ascii-4096', 'utf8-4096', 'varied-4096')},
    **{f'large-{step}': 'batch' for step in (8, 32, 1821)},
}


def selected_cases(json_reader):
    if not re.fullmatch(r'[a-z0-9][a-z0-9-]*', json_reader) or json_reader.endswith('-before'):
        raise ValueError(f'Invalid JSON reader {json_reader!r}')
    cases = []
    for case in fixed_work.matrix():
        if case.name not in READERS:
            continue
        before = READERS[case.name]
        if before not in case.candidates:
            raise ValueError(f'Missing baseline reader {before} for {case.name}')
        after = json_reader if case.suite == 'json' else before
        readers = (after,) if after == before else (after, before)
        cases.append(replace(case, candidates=readers, rivals=(before + '-before',)))
    if len(cases) != len(READERS) or {c.name for c in cases} != set(READERS):
        raise ValueError('Expected exactly one definition of each paired workload')
    return cases


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--json-reader', '--reader',
                        default=os.environ.get('JSON_READER', PROJECTED + '-host'),
                        help='candidate reader for both JSON stages')
    cases = selected_cases(parser.parse_args().json_reader)
    here = Path.cwd()
    # tools/ can be a symlink into a different checkout. Both backends must
    # execute HTTP from this staging directory to see these exact inputs.
    http = here / 'benchmarks/http'
    fixed_work.ROOT, fixed_work.HTTP = here, http
    revision_file = here / 'REVISION'
    revision = revision_file.read_text().strip()
    if not revision or len(revision.splitlines()) != 1:
        raise ValueError('Expected a single revision in REVISION')
    files = [Path(__file__).resolve(), Path(fixed_work.__file__).resolve(), revision_file]
    machine = (platform.system(), platform.machine())
    linux = machine == ('Linux', 'x86_64')
    cpu = 12 if linux else None
    if linux:
        os.sched_setaffinity(0, {cpu})
        processor = next(l for l in Path('/proc/cpuinfo').read_text().splitlines()
                         if l.startswith('model name'))
        names = dict(json='json-comparison-v3', protobuf='truffledata-consumer', http='static-only')
        check = http / 'target/release/head-probe'
    elif machine == ('Darwin', 'arm64'):
        import darwin_work
        darwin_work.ROOT, darwin_work.HTTP = here, http
        processor = subprocess.check_output(['sysctl', 'machdep.cpu.brand_string'], text=True).strip()
        names = dict(json='json-comparison-macos', protobuf='truffledata-consumer-macos', http='http-4')
        check = here / 'images/head-probe-4'
        files.append(Path(darwin_work.__file__).resolve())
        files.extend(here / directory / 'darwin_counters' for directory in ('before', 'images'))
    else:
        raise ValueError(f'Unsupported host {machine}')

    old = {suite: here / 'before' / name for suite, name in names.items()}
    new = {suite: here / 'images' / name for suite, name in names.items()}
    if linux:
        new['http'] = http / 'static-only'
    files.extend([*old.values(), *new.values(), check])
    http.mkdir(parents=True, exist_ok=True)
    subprocess.run([check, '--prepare'], cwd=http, check=True)
    inputs = sorted((http / 'inputs').iterdir())
    files.extend(inputs)
    hashes = {str(p): fixed_work.digest(p) for p in files}
    for path in files:
        if path.parent == here / 'before' or path.name == 'darwin_counters':
            if hashes[str(path)] != BASELINE_SHA256[path.name]:
                raise ValueError(f'Image differs from original capture: {path}')
    for case in cases:
        if case.suite == 'http' and hashes.get(str(http / 'inputs' / case.name)) != LARGE_SHA256:
            raise ValueError(f'Unexpected HTTP input for {case.name}')

    def observe(case, label):
        before = label.endswith('-before')
        engine = label.removesuffix('-before')
        image = (old if before else new)[case.suite]
        if linux:
            row = fixed_work.observe(case, image, engine, '/opt/elide-perf/perf', False)
        else:
            row = darwin_work.observe(case, image.parent, engine, False)
        # Validate the actual executable and reader before assigning the pair label.
        if row['command'] != case.command(str(image), engine, case.iterations):
            raise ValueError(f'Unexpected invocation for {case.name}/{label}')
        case.validate(row, engine, case.iterations)
        return dict(row, engine=label)

    host = dict(revision=revision, before=BEFORE, sha256=hashes, hostname=platform.node(),
                kernel=platform.release(), cpuinfo=processor, cpu=cpu, forks=4, smoke=False,
                cases=[asdict(c) for c in cases], started=time.time(), load=os.getloadavg())
    fixed_work.run_cases(here / 'runs/pair', cases, host, files, observe)


if __name__ == '__main__':
    main()
