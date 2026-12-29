#!/usr/bin/env python3
"""Fixed-work Native Image comparisons on Apple silicon. See docs/BENCHMARKS.md."""

import argparse
from dataclasses import asdict, replace
import json
import os
from pathlib import Path
import platform
import subprocess
import tempfile
import time

import fixed_work
from fixed_work import HTTP, ROOT, digest, matrix, run_cases


def resolve(images, suite, label):
    if label.endswith("-before"):
        image, engine = resolve(images, suite, label.removesuffix("-before"))
        return image.with_name(image.name + "-before"), engine
    if suite == "http":
        for slots in ("2", "4", "8"):
            if label in ("batch-" + slots, "httparse-" + slots):
                return images / ("http-" + slots), label[:-2]
        return images / "http-4", label
    return images / {"json": "json-comparison-macos", "protobuf": "truffledata-consumer-macos"}[suite], label


def variants(case, sweep, split, vector):
    if sweep and case.suite == "http" and case.name != "data-9":
        # Control for changes to executable layout on the close response.
        rivals = ("batch-2", "httparse-4")
        if case.name == "response-106":
            rivals += ("httparse-2", "httparse-8")
        return replace(case, candidates=("batch-4", "batch-8"), rivals=rivals)
    if case.name in ("json-generic-ingest", "json-generic-peak"):
        rivals = tuple(r for r in case.rivals if r != "simdjson-java" or vector)
        if split:
            paths = ("simdjson-generic-static", "simdjson-generic-runtime-plan", "simdjson-generic-interop")
            # Both planned paths use per-site limit 1 by default. Interop keeps the shared reader.
            alternatives = paths[:2] + (paths[2] + "-split1",) + tuple(path + "-split3" for path in paths)
            controls = tuple(path + "-shared" for path in paths[:2]) + (paths[2],)
            extra = ("simdjson-generic-projected",)
            if case.name.endswith("ingest"):
                extra += ("simdjson-generic-projected-runtime", "simdjson-generic-prepared")
            return replace(case, candidates=alternatives + extra, rivals=controls + rivals)
        return replace(case, rivals=rivals)
    return case


def pair_engines(case, engines):
    """Run named candidates in both images, preserving the workload's existing rivals."""
    engines = tuple(engines)
    if not engines or len(set(engines)) != len(engines) or not set(engines) <= set(case.candidates):
        raise ValueError(f"Choose distinct candidates from {case.candidates} for {case.name}")
    controls = tuple(engine + "-before" for engine in engines)
    return replace(case, candidates=engines, rivals=controls + case.rivals)


def pair_generated(case):
    """Pair the same decoders across images, keeping stock on the candidate image."""
    engines = ("generated-static", "generated-owned")
    if case.suite != "protobuf" or not set(engines).issubset(case.order(0)):
        raise ValueError(f"Expected both generated decoders in {case.name}")
    controls = tuple(engine + "-before" for engine in engines)
    if "stock" in case.rivals:
        controls += ("stock",)
    return replace(case, candidates=engines, rivals=controls)


def counters(stderr):
    lines = [s.split("=", 1)[1] for s in stderr.splitlines() if s.startswith("td-counters=")]
    if len(lines) != 1:
        raise ValueError(f"Expected exactly one counter record. {stderr}")
    data = json.loads(lines[0])
    for key in ("instructions", "cycles", "peak_rss_kib", "rss_before_kib", "rss_after_kib",
                "footprint_before_kib", "footprint_after_kib"):
        if type(data.get(key)) is not int or data[key] <= 0:
            raise ValueError(f"Invalid {key} in {stderr}")
    return data


def observe(case, images, label, smoke):
    n = min(case.iterations, 1000 if case.suite == "http" else 2) if smoke else case.iterations
    image, engine = resolve(images, case.suite, label)
    command = case.command(str(image), engine, n)
    with tempfile.TemporaryDirectory() as folder:
        for name in ("ctl", "ack"):
            os.mkfifo(Path(folder) / name)
        run = subprocess.run([images / "darwin_counters", "--", *command],
                             cwd=HTTP if case.suite == "http" else ROOT,
                             env=dict(LC_ALL="C", PATH="/usr/bin:/bin", TD_PERF_DIR=folder),
                             capture_output=True, text=True, timeout=180)
    if run.returncode:
        raise RuntimeError(f"{command} failed: {run.stdout}\n{run.stderr}")
    record = json.loads(run.stdout)
    case.validate(record, engine, n)
    data = counters(run.stderr)
    return dict(record, engine=label, command=command, **data,
                ns_per_item=record["elapsed_ns"] / record["count"],
                instructions_per_item=data["instructions"] / record["count"], stderr=run.stderr)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--revision", required=True)
    parser.add_argument("--images", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--suite", choices=("json", "protobuf", "http"))
    group.add_argument("--case", action="append", choices=[c.name for c in matrix()])
    parser.add_argument("--sweep", action="store_true", help="pair HTTP inline capacities 4 and 8 against 2")
    parser.add_argument("--split", action="store_true", help="compare JSON conversion cache controls")
    pairing = parser.add_mutually_exclusive_group()
    pairing.add_argument("--protobuf-confirmation", action="store_true",
                         help="use the same per-workload readers and controls as the Linux confirmation")
    pairing.add_argument("--pair-generated", action="store_true",
                         help="pair generated protobuf readers with truffledata-consumer-macos-before")
    pairing.add_argument("--pair-engine", action="append",
                         help="compare this candidate against its -before image (repeatable)")
    parser.add_argument("--smoke", action="store_true")
    parser.add_argument("--forks", type=int, default=8)
    parser.add_argument("--scale", type=int, default=1, help="multiply all work counts equally")
    args = parser.parse_args()
    if platform.system() != "Darwin" or platform.machine() != "arm64":
        parser.error("Requires macOS on Apple silicon")
    if args.forks < 4 or args.forks % 2 or args.scale < 1:
        parser.error("Use at least four forks, an even fork count and a positive scale")
    images = args.images.resolve()
    try:
        cases = fixed_work.select_cases(matrix(), args.suite, args.case, args.protobuf_confirmation)
    except ValueError as error:
        parser.error(str(error))
    if args.pair_generated:
        if any(c.suite != "protobuf" for c in cases):
            parser.error("--pair-generated requires protobuf cases")
        cases = [pair_generated(c) for c in cases]
    skipped = []
    if any(c.name == "json-generic-ingest" for c in cases):
        result = subprocess.run([images / "json-comparison-macos", "--available", "simdjson-java"])
        if result.returncode == 3:
            skipped.append("simdjson-java")
        else:
            result.check_returncode()
    cases = [variants(replace(c, iterations=c.iterations * args.scale), args.sweep, args.split,
                      not skipped) for c in cases]
    if args.pair_engine:
        if args.sweep or args.split:
            parser.error("Pair the same benchmark across revisions without --sweep or --split")
        try:
            cases = [pair_engines(c, args.pair_engine) for c in cases]
        except ValueError as error:
            parser.error(str(error))
    files = {images / "darwin_counters", Path(__file__).resolve(), Path(fixed_work.__file__).resolve()}
    for case in cases:
        for label in case.order(0):
            files.add(resolve(images, case.suite, label)[0])
    if any(c.suite == "http" for c in cases):
        capacities = ("2", "4", "8") if args.sweep else ("4",)
        for slots in capacities + (("4-before",) if args.pair_engine else ()):
            check = images / ("head-probe-" + slots)
            subprocess.run([check, "--prepare"], cwd=HTTP, check=True)
            files.add(check)
        files.update((HTTP / "inputs").iterdir())
    cpu = subprocess.check_output(["sysctl", "machdep.cpu.brand_string", "hw.memsize",
                                   "hw.ncpu", "hw.perflevel0.name", "hw.perflevel1.name"], text=True)
    host = dict(revision=args.revision, sha256={str(p): digest(p) for p in sorted(files)},
                hostname=platform.node(), kernel=platform.release(), macos=platform.mac_ver()[0],
                cpuinfo=cpu, affinity=None, counters="proc_pid_rusage v6, task including system, wait4 peak",
                forks=1 if args.smoke else args.forks, smoke=args.smoke, skipped=skipped,
                cases=[asdict(c) for c in cases], started=time.time(), load=os.getloadavg())
    run_cases(args.output, cases, host, files, lambda c, label: observe(c, images, label, args.smoke))


if __name__ == "__main__":
    main()
