"""Compare the same generated readers, workloads and full counts across both image builds."""
from dataclasses import asdict, replace
import json, os, sys, time
from pathlib import Path

sys.path.insert(0, 'tools/bench')
import fixed_work as fw
from darwin_memory import allocations

baseline = Path('../ram1/runs/main')
manifest = json.loads((baseline / 'manifest.json').read_text())
assert (baseline / 'complete.json').is_file()
assert manifest['hostname'] == os.uname().nodename
os.sched_setaffinity(0, {manifest['cpu']})
images = [(d/'images/truffledata-consumer').resolve() for d in (Path('.'),Path('../ram1'))]
assert fw.digest(images[1]) == manifest['sha256'][str(images[1])]
files = [*images, Path(fw.__file__), Path(__file__).resolve()]
assert fw.digest(files[2]) == next(v for k,v in manifest['sha256'].items() if k.endswith('fixed_work.py'))
names = ['full-decode', 'full-resident', 'full-heap', 'full-peak', 'sparse-resident', 'sparse-heap',
         'holdout-sparse-resident', 'large-resident', 'text-ascii-16-resident', 'text-ascii-256-resident',
         'text-utf8-256-resident', 'text-varied-4096-resident']
cases = [replace(c, candidates=tuple(c.candidates), rivals=(c.candidates[0]+'-before',))
         for c in map(lambda c: fw.Case(**c), manifest['cases']) if c.name in names]
assert [c.name for c in cases] == names
meta = dict(manifest, cases=[asdict(c) for c in cases], revision=Path('REVISION').read_text().strip(),
            baseline=manifest['revision'], started=time.time(), load=os.getloadavg(),
            sha256={str(p):fw.digest(p) for p in files})

def sample(case,label):
    engine = label.removesuffix('-before')
    image = images[int(label.endswith('-before'))]
    result = fw.observe(case, image, engine, '/opt/elide-perf/perf', False)
    return dict(result, engine=label)

fw.run_cases(Path('runs/pair'), cases, meta, files, sample)
report = {}
for case in cases:
    report[case.name] = {label: allocations(case, image, case.candidates[0])
                         for label, image in zip(case.order(0),images)}
Path('runs/pair/allocations.json').write_text(json.dumps(report,indent=2)+'\n')
