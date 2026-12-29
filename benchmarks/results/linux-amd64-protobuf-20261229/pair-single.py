"""Pair the generated readers with and without singleton storage on Linux."""
from dataclasses import asdict, replace
import json
import os
from pathlib import Path
import shutil
import sys
import tempfile
import time

sys.path.insert(0, "tools/bench")
import fixed_work as fw
from darwin_memory import allocations

NAMES = (
    "full-decode", "full-resident", "full-heap", "full-peak", "sparse-resident",
    "sparse-heap", "holdout-sparse-resident", "large-resident", "text-ascii-16-resident",
    "text-ascii-256-resident", "text-utf8-16-resident", "text-varied-4096-resident",
)


def run(folder):
    baseline = Path("../rebase/runs/main")
    manifest = json.loads((baseline / "manifest.json").read_text())
    assert (baseline / "complete.json").is_file()
    assert manifest["hostname"] == os.uname().nodename
    os.sched_setaffinity(0, {manifest["cpu"]})
    before = Path("../rebase/images/truffledata-consumer").resolve()
    assert fw.digest(before) == manifest["sha256"][str(before)]
    assert fw.digest(Path(fw.__file__)) == next(
        v for k, v in manifest["sha256"].items() if k.endswith("/fixed_work.py"))
    images = []
    for label, source in (("new", Path("images/truffledata-consumer")), ("before", before)):
        path = folder / label / source.name
        path.parent.mkdir()
        shutil.copyfile(source, path)
        path.chmod(0o500)
        assert fw.digest(path) == fw.digest(source)
        images.append(path)
    files = [*images, Path(fw.__file__), Path(__file__).resolve()]
    cases = [replace(c, candidates=tuple(c.candidates), rivals=(c.candidates[0] + "-before",))
             for c in (fw.Case(**meta) for meta in manifest["cases"]) if c.name in NAMES]
    assert tuple(c.name for c in cases) == NAMES
    host = dict(manifest, cases=[asdict(c) for c in cases], revision=Path("TRIAL").read_text().strip(),
                baseline=manifest["revision"], started=time.time(), load=os.getloadavg(),
                sha256={str(p): fw.digest(p) for p in files})

    def sample(case, label):
        engine = label.removesuffix("-before")
        image = images[int(label.endswith("-before"))]
        result = fw.observe(case, image, engine, "/opt/elide-perf/perf", False)
        return dict(result, engine=label)

    fw.run_cases(Path("runs/pair"), cases, host, files, sample)
    report = {}
    for case in cases:
        report[case.name] = {
            label: allocations(case, images[int(label.endswith("-before"))], case.candidates[0])
            for label in case.order(0)
        }
    Path("runs/pair/allocations.json").write_text(json.dumps(report, indent=2) + "\n")


with tempfile.TemporaryDirectory(dir="/dev/shm", prefix="td-single.") as scratch:
    run(Path(scratch))
