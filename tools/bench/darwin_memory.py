#!/usr/bin/env python3
"""Separate allocation, compiled-code and young-generation diagnostics on scored Mac images."""

import argparse
from dataclasses import replace
import json
import os
from pathlib import Path
import subprocess
import tempfile

from darwin_work import counters, resolve
from fixed_work import Case, digest


def replay(case, image, engine, young, tier=None):
    if tier == "interpret":
        case = replace(case, name=case.name.replace("-peak", "-interpret"),
                       args=(*case.args[:-1], "interpret"))
    command = case.command(str(image), engine, case.iterations)
    if young:
        command.insert(2, "-Xmn16m")
    if tier:
        command.insert(2, "-Dpolyglot.engine.TraceCompilation=true")
        if tier == "single":
            command.insert(2, "-Dpolyglot.engine.MultiTier=false")
    with tempfile.TemporaryDirectory() as tmp:
        for name in ("ctl", "ack"):
            os.mkfifo(Path(tmp) / name)
        result = subprocess.run([image.parent / "darwin_counters", "--", *command],
                                env=dict(PATH="/usr/bin:/bin", LC_ALL="C", TD_PERF_DIR=tmp),
                                capture_output=True, text=True, timeout=180, check=True)
    row = json.loads(result.stdout)
    case.validate(row, engine, case.iterations)
    trace = [s for s in result.stderr.splitlines() if s.startswith("[engine]")]
    if tier and any("Tier 2" in s for s in trace) != (tier != "interpret"):
        raise ValueError(f"Unexpected compilation for {command}: {trace}")
    return dict(row, **counters(result.stderr), young_generation="16m" if young else "default",
                control=tier, trace=trace)


def allocations(case, image, engine):
    result = subprocess.run([image, "-Xmx1g", "-Dpolyglot.engine.TraceCompilation=true",
                             engine, *case.args, "memory"], check=True, timeout=180,
                            env=dict(PATH="/usr/bin:/bin", LC_ALL="C"), capture_output=True, text=True)
    data = json.loads(result.stdout)
    traces = [line for line in result.stderr.splitlines() if "opt done" in line]
    if (data["engine"] != engine or data["checksum"] != case.checksum
            or data["guest_compiled"] != (case.args[-1] not in ("ingest", "decode", "interpret"))
            or (data["guest_compiled"] and not any("Tier 2" in s for s in traces))):
        raise ValueError(f"Invalid allocation or compilation control {result}")
    return dict(data, compilation=traces)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("images", "scores", "output"):
        parser.add_argument("--" + arg, required=True, type=Path)
    parser.add_argument("--cell", action="append", required=True, metavar="GROUP=ENGINE,ENGINE")
    parser.add_argument("--tiers", action="store_true", help="add traced tier controls for peak reads")
    args = parser.parse_args()
    manifest = json.loads((args.scores / "manifest.json").read_text())
    if (manifest["smoke"] or not (args.scores / "complete.json").is_file()
            or manifest["hostname"] != os.uname().nodename):
        parser.error("Choose a complete non-smoke score from this host")
    cases = {c["name"]: Case(**c) for c in manifest["cases"]}
    results = {}
    for group in args.cell:
        name, labels = group.split("=", 1)
        case = cases[name]
        if case.suite == "http" or case.args[-1] == "plan-open":
            parser.error("Use a reused JSON or protobuf case")
        for engine in labels.split(","):
            if engine not in case.order(0):
                parser.error("Choose an engine included in the scored case")
            image, command_engine = resolve(args.images.resolve(), case.suite, engine)
            for f in (image, image.parent / "darwin_counters"):
                if digest(f) != manifest["sha256"][str(f)]:
                    parser.error(f"Binary changed since scoring: {f}")
            print(name, engine, flush=True)
            # ABBA in fresh processes. Never put diagnostics in a scoreboard.
            samples = [replay(case, image, command_engine, young) for young in (False, True, True, False)]
            results.setdefault(name, {})[engine] = dict(samples=samples, memory=allocations(case, image, command_engine))
            if args.tiers and case.args[-1] == "peak":
                order = ("peak", "interpret", "single")
                results[name][engine]["tiers"] = [
                    replay(case, image, command_engine, True, tier) for tier in order + order[::-1]]
    with args.output.open("x") as stream:
        json.dump(dict(diagnostic_only=True, scores_sha256=digest(args.scores / "samples.jsonl"),
                       harness_sha256=digest(Path(__file__)), results=results), stream, indent=2)
        stream.write("\n")


if __name__ == "__main__":
    main()
