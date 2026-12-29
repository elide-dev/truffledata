"""Separate executable residency from anonymous memory during Linux RSS replay."""
import collections, sys, json, os, shutil, re
from pathlib import Path
sys.path.insert(0, 'text/tools/bench')
import fixed_profile as fp
from fixed_work import Case, digest

manifest = json.load(open("text/runs/main/manifest.json"))
os.sched_setaffinity(0, {manifest['cpu']})
original = Path("text/images/truffledata-consumer").resolve()
sha = digest(original)
assert sha == manifest['sha256'][str(original)]
cases = {c["name"]:Case(**c) for c in manifest["cases"]}
names = ['full-peak','full-resident','text-ascii-256-resident','sparse-heap']
output = Path(sys.argv[1])
output.mkdir()
def stage(label, drop):
    f = (output/label).resolve()
    with original.open("rb") as src, f.open('xb') as dst:
        shutil.copyfileobj(src, dst)
        dst.flush()
        os.fsync(dst.fileno())
    f.chmod(0o755)
    assert digest(f) == sha
    if drop:
        with f.open('rb') as src:
            os.posix_fadvise(src.fileno(), 0, 0, os.POSIX_FADV_DONTNEED)
    return f

read_status = fp.read_memory
def read_process(pid):
    data = read_status(pid)
    image = os.readlink(f'/proc/{pid}/exe')
    maps = collections.defaultdict(collections.Counter)
    for line in Path(f'/proc/{pid}/smaps').read_text().splitlines():
        if re.match('^[0-9a-f]+-',line):
            parts = line.split(None, 5)
            if len(parts) == 6 and parts[-1] == image:
                category = "image-" + parts[1]
            elif len(parts) == 6 and parts[-1].startswith('/'):
                category = "libraries"
            else:
                category = "other"
        elif line.startswith(('Rss:', 'Anonymous:', 'FilePmdMapped:','Private_Dirty:')):
            maps[category][line.split(':')[0]] += int(line.split()[1])
    data['maps_kib'] = maps
    return data
fp.read_memory = read_process
images = dict(original=original, staged=stage('staged', False), reloaded=stage('reloaded', True))
for path in images.values():assert digest(path)==sha
with (output/'samples.jsonl').open("x") as out:
    for name in names:
        case=cases[name]
        for i in range(8):
            order=list(images)
            order=order[i%3:]+order[:i%3]
            for label in order:
                for reader in [e for e in case.order(i) if e!='stock-interop']:
                    data=fp.memory_window(case,images[label],reader)
                    print(json.dumps(dict(group=name, reader=reader, fork=i, sha256=sha, label=label, **data)),file=out,flush=True)
        print(name,flush=True)
