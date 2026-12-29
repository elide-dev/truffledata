"""Check default SVM and two memory controls using the same executable and fixed work."""
import sys,json,os,shutil,tempfile
from pathlib import Path
sys.path.insert(0,'text/tools/bench')
import fixed_work as fw
from fixed_profile import memory_window
manifest = json.load(open('text/runs/main/manifest.json'))
os.sched_setaffinity(0, {manifest['cpu']})
original = Path('text/images/truffledata-consumer').resolve()
sha = fw.digest(original)
assert sha == manifest['sha256'][str(original)]
options = {'disk': (), 'tmpfs': (), 'young': ('-Xmn16m',), 'proportionate': ('-XX:InitialCollectionPolicy=Proportionate',)}
class Probe(fw.Case):
    def command(self,image,engine,n):
        cmd=super().command(image,engine,n)
        cmd[2:2]=options[label]
        return cmd
cases = {c["name"]:Probe(**c) for c in manifest["cases"]}
names = ['full-peak','full-resident','text-ascii-256-resident','sparse-heap','full-decode','holdout-sparse-resident','large-resident']
with tempfile.TemporaryDirectory(dir='/dev/shm') as folder, open(sys.argv[1],'x') as out:
    temp=Path(folder)/original.name
    shutil.copy2(original,temp)
    assert fw.digest(temp)==sha
    for name in names:
        c=cases[name]
        for i in range(4):
            order=list(options)
            for label in order[i:]+order[:i]:
                for e in c.order(i):
                    if e=='stock-interop':continue
                    image=original if label=='disk' else temp
                    row=fw.observe(c,image,e,'/opt/elide-perf/perf',False)
                    print(json.dumps(dict(group=name, fork=i, label=label,sha256=sha,**row)),file=out,flush=True)
        print(name,flush=True)
    assert fw.digest(temp)==fw.digest(original)==sha
