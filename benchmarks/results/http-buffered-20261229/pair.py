"""Pair production HTTP images with the previous archived binaries."""
from dataclasses import asdict, replace
import os
from pathlib import Path
import platform
import subprocess
import sys
import time

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path.cwd() / "tools/bench"))
import fixed_work

BEFORE = "0129afadff2a3e12075d59ec9a7d6ac2de97c700"
BASELINE = {
    "static-only": "95f4a5fc73ac1f87bd24d4f102bd505839ec988624513139d7872c54cf2f44e4",
    "http-4": "5cdd68ed037367f84dcecd80a80784d7ddc138beb43ea7a08a2111c1b1218887",
    "darwin_counters": "a0dc10af9d4701dc25bfe70cbb04f9eb94420ed8780cb3b21fc4dc0c6bce144c",
}


def main():
    cases = [replace(c, rivals=("batch-before",)) for c in fixed_work.matrix()
             if c.suite == "http" and c.name != "data-9"]
    here = Path.cwd()
    http = here / "benchmarks/http"
    revision = (here / "REVISION").read_text().strip()
    files = [Path(__file__).resolve(), Path(fixed_work.__file__).resolve(), here / "REVISION"]
    linux = platform.system() == "Linux"
    if linux:
        cpu = 12
        os.sched_setaffinity(0, {cpu})
        processor = next(l for l in Path("/proc/cpuinfo").read_text().splitlines()
                         if l.startswith("model name"))
        image = http / "static-only"
        check = http / "target/release/head-probe"
    else:
        import darwin_work
        cpu = None
        processor = subprocess.check_output(["sysctl", "machdep.cpu.brand_string"], text=True).strip()
        image = here / "images/http-4"
        check = here / "images/head-probe-4"
        files.append(Path(darwin_work.__file__).resolve())
        files.extend(here / d / "darwin_counters" for d in ("before", "images"))
    old = here / "before" / image.name
    subprocess.run([check, "--prepare"], cwd=http, check=True)
    files.extend([old, image, check, *sorted((http / "inputs").iterdir())])
    hashes = {str(p): fixed_work.digest(p) for p in files}
    for path in files:
        if path == old or path.name == "darwin_counters":
            if hashes[str(path)] != BASELINE[path.name]:
                raise ValueError(f"Unexpected baseline for {path}")

    def observe(case, label):
        binary = old if label == "batch-before" else image
        engine = label.removesuffix("-before")
        if linux:
            row = fixed_work.observe(case, binary, engine, "/opt/elide-perf/perf", False)
        else:
            row = darwin_work.observe(case, binary.parent, engine, False)
        if row["command"] != case.command(str(binary), engine, case.iterations):
            raise ValueError(f"Unexpected invocation for {case.name}/{label}")
        case.validate(row, engine, case.iterations)
        return dict(row, engine=label)

    host = dict(revision=revision, before=BEFORE, sha256=hashes, hostname=platform.node(),
                kernel=platform.release(), cpuinfo=processor, cpu=cpu, forks=6, smoke=False,
                cases=[asdict(c) for c in cases], started=time.time(), load=os.getloadavg())
    fixed_work.run_cases(here / "runs/pair", cases, host, files, observe)


if __name__ == "__main__":
    main()
