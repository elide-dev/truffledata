"""Run from the repository root with 0.30.0 in before/ and 0.31.0 in images/."""
from dataclasses import asdict, replace
import os
from pathlib import Path
import platform
import subprocess
import sys
import time

sys.path.insert(0, 'tools/bench')
import fixed_work


def main():
    here = Path.cwd()
    linux = platform.system() == 'Linux'
    version = 'ee3687c9363600cb3457d06d4da6a08fd6ed00fe'
    cpu = 12 if linux else None
    perf = '/opt/elide-perf/perf'
    if linux:
        os.sched_setaffinity(0, {cpu})
        names = {'json': 'json-comparison-v3', 'protobuf': 'truffledata-consumer'}
        processor = next(l for l in Path('/proc/cpuinfo').read_text().splitlines() if l.startswith('model name'))
    else:
        import darwin_work
        names = {'json': 'json-comparison-macos', 'protobuf': 'truffledata-consumer-macos'}
        processor = subprocess.check_output(['sysctl', 'machdep.cpu.brand_string'], text=True).strip()
    files = [Path(__file__).resolve(), Path(fixed_work.__file__).resolve()]
    if not linux:
        files.append(Path(darwin_work.__file__).resolve())
    for directory in ('before', 'images'):
        files.extend(here / directory / n for n in names.values())
        if not linux:
            files.append(here / directory / 'darwin_counters')
    if not linux:
        assert fixed_work.digest(files[-1]) == fixed_work.digest(here / 'before/darwin_counters')
    readers = {
        'full-plan-open': 'generated-static', 'full-resident': 'generated-host',
        'large-decode': 'slab', 'text-ascii-4096-resident': 'generated-host',
        'text-utf8-4096-resident': 'generated-host', 'text-varied-4096-resident': 'generated-host',
        'json-generic-plan-open': 'simdjson-generic-static',
        'json-generic-ingest': 'simdjson-generic-projected', 'json-generic-peak': 'simdjson-generic-projected',
    }
    cases = []
    for case in fixed_work.matrix():
        if case.name in readers:
            reader = readers[case.name]
            assert reader in case.candidates
            cases.append(replace(case, candidates=(reader,), rivals=(reader + '-before',)))
    assert len(cases) == len(readers)

    def observe(case, label):
        image_dir = here / ('before' if label.endswith('-before') else 'images')
        engine = case.candidates[0]
        if linux:
            row = fixed_work.observe(case, image_dir / names[case.suite], engine, perf, False)
        else:
            row = darwin_work.observe(case, image_dir, engine, False)
        return dict(row, engine=label)

    host = dict(revision=version, before='5d49f20946452b692e304dd1ecfac75985abec0e',
                sha256={str(p): fixed_work.digest(p) for p in files}, hostname=platform.node(),
                kernel=platform.release(), cpuinfo=processor, cpu=cpu, forks=4, smoke=False,
                cases=[asdict(c) for c in cases], started=time.time(), load=os.getloadavg())
    fixed_work.run_cases(here / 'runs/myna-pair', cases, host, files, observe)


if __name__ == '__main__':
    main()
