"""Pair identical Native Image protobuf readers across the two revisions."""
from dataclasses import asdict, replace
from pathlib import Path
import json
import os
import sys
import time

sys.path.insert(0, 'tools/bench')
import fixed_work as fw

root = Path.cwd()
scores = root.parent / 'tag/runs/main'
manifest = json.loads((scores / 'manifest.json').read_text())
assert (scores / 'complete.json').is_file()
assert manifest['hostname'] == os.uname().nodename
cpu = manifest['cpu']
os.sched_setaffinity(0, {cpu})
images = [p / 'images/truffledata-consumer' for p in [root, root.parent/'tag']]
assert fw.digest(images[1]) == manifest['sha256'][str(images[1])]
copies = [root.parent/'mapping'/name for name in ('text-copy','tag-copy')]
assert list(map(fw.digest, images)) == list(map(fw.digest, copies))
images = copies
files = [*images, Path(fw.__file__), Path(__file__).resolve()]
assert fw.digest(files[2]) == next(v for k,v in manifest['sha256'].items() if k.endswith('fixed_work.py'))
names = ['full-decode', 'full-resident', 'holdout-sparse-resident',
         'text-ascii-16-resident', 'text-ascii-256-resident', 'text-ascii-4096-resident',
         'text-utf8-16-resident', 'text-utf8-256-resident', 'text-utf8-4096-resident',
         'text-varied-4096-resident']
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

fw.run_cases(Path('runs/mapped'), cases, meta, files, sample)
