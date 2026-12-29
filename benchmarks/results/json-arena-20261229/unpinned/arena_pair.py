"""Compare JSON plan-open and reused reads on two Native Image binaries."""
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
    cpu = 12 if linux else None
    files = [Path(__file__).resolve(), Path(fixed_work.__file__).resolve()]
    if linux:
        os.sched_setaffinity(0, {cpu})
        processor = next(l for l in Path('/proc/cpuinfo').read_text().splitlines() if l.startswith('model name'))
        image = 'json-comparison-v3'
    else:
        import darwin_work
        image = 'json-comparison-macos'
        processor = subprocess.check_output(['sysctl', 'machdep.cpu.brand_string'], text=True).strip()
        files.append(Path(darwin_work.__file__).resolve())
        for directory in ('images', 'after'):
            files.append(here / directory / 'darwin_counters')
        assert fixed_work.digest(files[-1]) == fixed_work.digest(files[-2])
    for directory in ('images', 'after'):
        files.append(here / directory / image)
    tests = {
        'json-generic-plan-open': ('simdjson-generic-static', 'simdjson-generic-runtime-plan'),
        'json-generic-ingest': ('simdjson-generic-projected', 'simdjson-generic-static'),
        'json-generic-peak': ('simdjson-generic-projected',),
    }
    cases = []
    for case in fixed_work.matrix():
        if case.name in tests:
            engines = tests[case.name]
            n = case.iterations * (4 if case.name.endswith('-plan-open') else 1)
            cases.append(replace(case, iterations=n, candidates=engines,
                                 rivals=tuple(engine + '-before' for engine in engines)))
    assert len(cases) == len(tests)

    def observe(case, label):
        image_dir = here / ('images' if label.endswith('-before') else 'after')
        engine = label.removesuffix('-before')
        if linux:
            row = fixed_work.observe(case, image_dir / image, engine, '/opt/elide-perf/perf', False)
        else:
            row = darwin_work.observe(case, image_dir, engine, False)
        return dict(row, engine=label)

    host = dict(revision=Path('REVISION').read_text().strip(),
                before='ee03063f7e568edf0a7f07f2adf8c1911ac547a4',
                sha256={str(p): fixed_work.digest(p) for p in files}, hostname=platform.node(),
                kernel=platform.release(), cpuinfo=processor, cpu=cpu, forks=4, smoke=False,
                cases=[asdict(c) for c in cases], started=time.time(), load=os.getloadavg())
    fixed_work.run_cases(here / 'runs/arena-pair', cases, host, files, observe)


if __name__ == '__main__':
    main()
