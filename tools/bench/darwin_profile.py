#!/usr/bin/env python3
"""Capture macOS main-thread stacks, JFR and NMT for scored fixed-work cells."""

import argparse
import collections
import json
import math
import os
from pathlib import Path
import re
import select
import statistics
import subprocess
import tempfile
import time

from darwin_work import resolve
from fixed_work import HTTP, Case, digest


ENV = {"PATH": "/usr/bin:/bin", "LC_ALL": "C"}
SAMPLE_NS = 1_000_000_000


class SamplingOverlap(ValueError):
    """The sample includes time waiting at a fixed-work gate."""


def compiled_roots(log):
    # macOS sample has no jitdump support. Resolve anonymous PCs only inside
    # code ranges logged by Truffle in this exact process.
    pattern = (r"^\[engine\] opt done\s+engine=\d+\s+id=\d+\s+(.+?)\s*\|Tier (\d+)\|"
               r".*?\|CodeSize\s+(\d+)\|Addr (0x[0-9a-fA-F]+)\|")
    return [dict(root=root, tier=int(tier), length=int(length), start=int(start, 16))
            for root, tier, length, start in re.findall(pattern, log, re.M)]


def main_thread(report, pid, roots=()):
    # Match the PID, not the process name, which sample may truncate.
    if not re.search(rf"^Process: .*\[{pid}\]$", report, re.M):
        raise ValueError("Wrong sampled process")
    main = re.search(r"^    (\d+) Thread_.*com\.apple\.main-thread.*\n((?:    [ +|:!].+\n)+)", report, re.M)
    if not main or int(main[1]) < 100:
        raise ValueError("Missing or short main-thread sample")
    if re.search(r"FixedWork[.:_]+(?:stop|command)| _*read(?:_nocancel)?  \(in libsystem_kernel", main[2]):
        raise SamplingOverlap("Sampling overlapped a FIFO wait")
    # Indentation gives the call tree. Subtract each child's inclusive weight
    # from its parent to recover main-thread self samples only.
    stack, leaves = [], collections.Counter()
    for line in main[2].splitlines():
        entry = re.match(r"([ |+:!]+)(\d+) (.+)", line)
        if not entry:
            raise ValueError(f"Unexpected stack line: {line}")
        depth, count = len(entry[1]), int(entry[2])
        name = entry[3].split("  (in ")[0]
        if "<unknown binary>" in entry[3]:
            pc = re.search(r"\[(0x[0-9a-fA-F]+)\]$", entry[3])
            if pc:
                address = int(pc[1], 16)
                owners = {(r["root"], r["tier"]) for r in roots
                          if r["start"] <= address < r["start"] + r["length"]}
                if len(owners) == 1:
                    root, tier = owners.pop()
                    name = f"[Truffle tier {tier}] {root}"
        while stack and stack[-1][0] >= depth:
            stack.pop()
        if stack:
            leaves[stack[-1][1]] -= count
        leaves[name] += count
        stack.append((depth, name))
    if sum(leaves.values()) != int(main[1]) or min(leaves.values()) < 0:
        raise ValueError("Inconsistent main-thread sample counts")
    unknown = sum(n for name, n in leaves.items() if name.startswith(("???", "0x")))
    jit = sum(n for name, n in leaves.items() if name.startswith("[Truffle tier "))
    return dict(samples=int(main[1]), unknown_leaves=unknown, jit_leaves=jit,
                top_leaves=(+leaves).most_common(10))


def gate(child, control, message):
    deadline = time.monotonic() + 120
    while child.poll() is None and time.monotonic() < deadline:
        if select.select([control], [], [], 0.25)[0]:
            if control.read(32) == message:
                return
            break
    raise RuntimeError(f"Missing {message!r} for {child.args}, exit {child.poll()}")


def capture(case, image, engine, iterations, directory):
    jfr, report = directory / "process.jfr", directory / "sample.txt"
    command = case.command(str(image), engine, iterations)
    command[1:1] = ["-XX:+PrintNMTStatistics",
                    f"-XX:StartFlightRecording=filename={jfr},settings=profile,dumponexit=true"]
    if case.suite != "http":
        command.insert(1, "-Dpolyglot.engine.TraceCompilation=true")
    log = directory / "record.log"
    with tempfile.TemporaryDirectory() as folder, log.open("wb") as output:
        ctl, ack = (Path(folder) / name for name in ("ctl", "ack"))
        os.mkfifo(ctl)
        os.mkfifo(ack)
        with ctl.open("r+b", buffering=0) as control, ack.open("r+b", buffering=0) as reply:
            with subprocess.Popen(command, cwd=HTTP if case.suite == "http" else directory,
                                  env=dict(ENV, TD_PERF_DIR=folder), stdout=output,
                                  stderr=subprocess.STDOUT) as child:
                try:
                    gate(child, control, b"enable\n")
                    reply.write(b"ack\n")
                    # Keep the target alive through symbolication, even when
                    # the loop ends while sample is writing the report.
                    with (directory / "sample.log").open("wb") as sampler_log:
                        subprocess.run(["/usr/bin/sample", str(child.pid), "1", "1", "-file", report],
                                       check=True, timeout=60, env=ENV, stdout=sampler_log,
                                       stderr=subprocess.STDOUT)
                    gate(child, control, b"disable\n")
                    reply.write(b"ack\n")
                    if child.wait(timeout=60):
                        raise RuntimeError(f"Diagnostic replay failed, see {log}")
                finally:
                    if child.poll() is None:
                        child.kill()
    text = log.read_text(errors="replace")
    rows = [json.loads(line) for line in text.splitlines() if line.startswith("{")]
    if len(rows) != 1 or "Native memory tracking" not in text:
        raise ValueError(f"Missing unique result or native memory report in {log}")
    case.validate(rows[0], engine, iterations)
    with jfr.open("rb") as stream:
        if stream.read(4) != b"FLR\x00" or jfr.stat().st_size < 68:
            raise ValueError(f"Invalid flight recording {jfr}")
    roots = compiled_roots(text)
    if case.args and case.args[-1] in ("peak", "resident", "heap") and not any(
            r["tier"] == 2 for r in roots):
        raise ValueError(f"Missing compiled guest root in {log}")
    return child.pid, dict(command=command, record=rows[0], jfr_sha256=digest(jfr),
                           log_sha256=digest(log), compiled_roots=roots, sample_sha256=digest(report))


def profile(case, image, engine, iterations, directory):
    directory.mkdir(parents=True)
    # A faster replay can finish before the one-second sampler. Preserve the
    # rejected evidence and recalibrate once using the validated replay time.
    rejected = None
    while True:
        pid, row = capture(case, image, engine, iterations, directory)
        report = (directory / "sample.txt").read_text(errors="replace")
        try:
            row.update(main_thread(report, pid, row["compiled_roots"]))
        except SamplingOverlap:
            elapsed = row["record"]["elapsed_ns"]
            if rejected is not None or elapsed >= SAMPLE_NS:
                raise
            rejected = directory / "short-replay"
            rejected.mkdir()
            for name in ("sample.txt", "sample.log", "record.log", "process.jfr"):
                (directory / name).rename(rejected / name)
            (rejected / "rejected.json").write_text(json.dumps(row, indent=2) + "\n")
            iterations = min(8 * iterations, math.ceil(2 * SAMPLE_NS * iterations / elapsed))
            print(case.name, engine, "short replay, retrying", iterations, flush=True)
            continue
        if rejected is not None:
            row["short_replay_sha256"] = digest(rejected / "rejected.json")
        return row


def profile_image(score_image, suite):
    suffix = "-before" if score_image.name.endswith("-before") else ""
    if suite == "http":
        name = score_image.name.removesuffix("-before") + "-profile"
    else:
        name = "consumer-macos-profile" if suite == "protobuf" else "json-macos-profile"
    return score_image.with_name(name + suffix)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("images", "scores", "output"):
        parser.add_argument("--" + arg, required=True, type=Path)
    parser.add_argument("--cell", action="append", required=True, metavar="GROUP=ENGINE,ENGINE")
    args = parser.parse_args()
    manifest = json.loads((args.scores / "manifest.json").read_text())
    if manifest["smoke"] or not (args.scores / "complete.json").is_file():
        parser.error("Choose a complete scored run")
    if manifest["hostname"] != os.uname().nodename:
        parser.error("Profile on the original host")
    cases = {c["name"]: Case(**c) for c in manifest["cases"]}
    scores = args.scores / "samples.jsonl"
    times = collections.defaultdict(list)
    binaries = collections.defaultdict(set)
    for line in scores.read_text().splitlines():
        row = json.loads(line)
        binaries[row["group"], row["engine"]].add(Path(row["command"][0]).name)
        times[row["group"], row["engine"]].append(row["elapsed_ns"] / row["count"])
    out = args.output.resolve()
    out.mkdir(parents=True)
    results, hashes = {}, {}
    for selection in args.cell:
        group, names = selection.split("=", 1)
        case = cases[group]
        for label in names.split(","):
            timings = times[group, label]
            if label not in case.candidates + case.rivals or len(timings) != manifest["forks"]:
                parser.error(f"Unknown or incomplete cell {group}={label}")
            score_image, engine = resolve(args.images, case.suite, label)
            if binaries[group, label] != {score_image.name}:
                parser.error(f"Score image changed for {group}={label}. Use the runner from the capture.")
            image = profile_image(score_image, case.suite).resolve()
            if str(image) not in hashes:
                hashes[str(image)] = digest(image)
            batch = 1 if case.suite == "http" or case.args[-1] == "plan-open" else 32
            iterations = math.ceil(2 * SAMPLE_NS / (batch * statistics.median(timings)))
            print(group, label, iterations, flush=True)
            directory = out / group / label
            row = profile(case, image, engine, iterations, directory)
            (directory / "diagnostics.json").write_text(json.dumps(row, indent=2) + "\n")
            results.setdefault(group, {})[label] = row
    if hashes != {name: digest(Path(name)) for name in hashes}:
        raise ValueError("Profile image changed during capture")
    report = dict(diagnostic_only=True, revision=manifest["revision"], hostname=manifest["hostname"],
                  scores_sha256=digest(scores), binary_sha256=hashes,
                  harness_sha256=digest(Path(__file__)), results=results)
    (out / "profiles.json").write_text(json.dumps(report, indent=2) + "\n")


if __name__ == "__main__":
    main()
