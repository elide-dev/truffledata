#!/usr/bin/env python3
"""Replay the named CodSpeed CPU regions under the repository's local amd64 Callgrind setup."""

import argparse
import gzip
import json
import re
import subprocess
import tempfile
from pathlib import Path

from bench import ROOT, digest, instructions


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--binary", type=Path, default=ROOT / "bazel-bin/benchmarks/truffledata-simulation"
    )
    parser.add_argument("--image", default="td-valgrind-trixie")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    binary = args.binary.resolve(strict=True)
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    image_id = subprocess.check_output(
        ["docker", "image", "inspect", args.image, "--format", "{{.Id}}"], text=True
    ).strip()
    docker = ["docker", "run", "--rm", "--platform", "linux/amd64"]
    version = subprocess.check_output(
        [*docker, image_id, "valgrind", "--version"], text=True
    ).strip()
    manifest = json.loads((ROOT / "benchmarks/cases.json").read_text())
    cases = {}
    for case in manifest:
        name = case["name"]
        if not name.startswith("plan-"):
            continue
        uri = f"benchmarks/cases.json::native-aot/{name}[rows=256,iterations=8]"
        with tempfile.TemporaryDirectory() as directory:
            tmp = Path(directory).resolve()
            command = [
                *docker,
                "-v",
                f"{binary}:/bench:ro",
                "-v",
                f"{tmp}:/out",
                image_id,
                "valgrind",
                "--tool=callgrind",
                "--toggle-collect=__codspeed_root_frame__databench",
                "--callgrind-out-file=/out/region",
                "/bench",
                name,
            ]
            result = subprocess.run(
                command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=300
            )
            if result.returncode:
                raise RuntimeError(result.stdout)
            checks = [
                json.loads(line) for line in result.stdout.splitlines() if line.startswith("{")
            ]
            if checks != [dict(case=name, checksum=case["checksum"], iterations=8, rows=256)]:
                raise ValueError(f"Unexpected checksum or operation count: {checks}")
            for path in tmp.glob("region*"):
                path.rename(path.with_suffix(path.suffix + ".out"))
            ir = instructions(tmp, uri)
            collected = re.findall(r"Collected\s+: ([\d,]+)", result.stdout)
            if len(collected) != 1 or int(collected[0].replace(",", "")) != ir:
                raise ValueError(
                    f"Callgrind total disagrees with region for {name}: {collected}, {ir}"
                )
            for path in tmp.glob("*.out"):
                if f"desc: Trigger: Client Request: {uri}\n" in path.read_text():
                    (output / f"{name}.out.gz").write_bytes(
                        gzip.compress(path.read_bytes(), mtime=0)
                    )
            cases[name] = dict(
                instructions=ir, instructions_per_row=ir / (256 * 8), checksum=case["checksum"]
            )
            print(f"{name} {ir:,} instructions", flush=True)
    report = dict(binary_sha256=digest(binary), container=image_id, valgrind=version, cases=cases)
    (output / "counts.json").write_text(json.dumps(report, indent=2) + "\n")


if __name__ == "__main__":
    main()
