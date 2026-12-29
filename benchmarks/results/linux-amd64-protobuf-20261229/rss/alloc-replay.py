"""Replay allocations on the same score image after temporary staging ends."""
import json, os,sys,subprocess,statistics
from pathlib import Path
sys.path.insert(0,'tools/bench')
from fixed_work import Case,digest
from darwin_memory import allocations
run=Path(sys.argv[1])
scores=run/'main'
manifest=json.loads((scores/'manifest.json').read_text())
image=Path('images/truffledata-consumer').resolve()
assert manifest['hostname']==os.uname().nodename and (scores/'complete.json').exists()
assert [digest(image)] == [v for k,v in manifest['sha256'].items() if k.endswith('/truffledata-consumer')]
os.sched_setaffinity(0,{manifest['cpu']})
report={}
for case in map(lambda c:Case(**c),manifest['cases']):
 if case.args[-1]=='plan-open':continue
 for engine in case.order(0):
  data=allocations(case,image,engine)
  assert data['runtime']=='svm' and data['mode']==case.args[0] and data['stage']==case.args[-1] and data['rows']==32
  assert len(data['java_bytes_per_row'])==3
  report.setdefault(case.name,{})[engine]=data
  print(case.name,engine,statistics.median(data['java_bytes_per_row']),len(data['compilation']),flush=True)
assert [digest(image)] == [v for k,v in manifest['sha256'].items() if k.endswith('/truffledata-consumer')]
out=run/'allocations.json'
out.write_text(json.dumps(dict(diagnostic_only=True,revision=manifest['revision'],cpu=manifest['cpu'],scores_sha256=digest(scores/'samples.jsonl'),binary_sha256=digest(image),harness_sha256=digest(Path(__file__)),results=report),indent=2)+'\n')
