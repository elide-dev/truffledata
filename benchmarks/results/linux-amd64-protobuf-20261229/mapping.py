"""Compare paired RSS, including the effect of fresh file mappings on identical images."""
import sys,json,os,shutil
from pathlib import Path
sys.path.insert(0,"text/tools/bench")
import fixed_profile as fp
from fixed_work import Case,digest
m=json.load(open("text/runs/pair/manifest.json"))
os.sched_setaffinity(0,{m['cpu']})
folder=Path('mapping')
folder.mkdir()
files={}
for label in ('tag','text'):
    orig=Path(label+'/images/truffledata-consumer').resolve()
    assert digest(orig)==m['sha256'][str(orig)]
    files[label]=orig
    fresh=(folder/(label+'-copy')).resolve()
    with orig.open('rb') as src, fresh.open('xb') as out:shutil.copyfileobj(src,out)
    fresh.chmod(0o755)
    assert digest(fresh)==digest(orig)
    files[label+'-copy']=fresh
names=['full-resident','text-ascii-4096-resident','text-utf8-256-resident']
for case in map(lambda x:Case(**x),m['cases']):
    if case.name not in names: continue
    for i in range(4):
        readers=list(files)
        readers=readers[i:]+readers[:i]
        for label in readers:
            data=fp.memory_window(case,files[label],case.candidates[0])
            print(json.dumps(dict(group=case.name,round=i,image=label,sha256=digest(files[label]),**data)),flush=True)
