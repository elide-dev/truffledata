#!/usr/bin/env python3
"""Capture Linux diagnostic profiles for selected fixed-work score cells."""

import argparse
import collections
import gzip
import json
import math
import os
from pathlib import Path
import re
import select
import statistics
import subprocess
import tempfile

from fixed_work import HTTP, Case, digest


def checked(command, cwd, env):
    result = subprocess.run(command, cwd=cwd, env=env, capture_output=True, text=True,
                            errors="replace", timeout=240)
    if result.returncode:
        raise RuntimeError(f"{command}: {result.stdout}\n{result.stderr}")
    return result


def read_memory(pid):
    """Read the paused score process, including native allocations and mapped code."""
    status = Path(f"/proc/{pid}/status").read_text()
    fields = {key: int(value) for key, value in re.findall(
        r"^(VmHWM|VmRSS|RssAnon|RssFile|RssShmem):\s+(\d+) kB$", status, re.M)}
    if len(fields) != 5 or not fields["VmHWM"]:
        raise ValueError("Missing process memory counters")
    return fields


def memory_window(case, image, engine):
    """Use the same handshake as perf, pausing outside both ends of the fixed loop."""
    command = case.command(str(image), engine, case.iterations)
    snapshots = {}
    with tempfile.TemporaryDirectory() as folder:
        ctl, ack = (Path(folder) / name for name in ("ctl", "ack"))
        os.mkfifo(ctl)
        os.mkfifo(ack)
        with ctl.open("r+b", buffering=0) as control, ack.open("r+b", buffering=0) as reply:
            with subprocess.Popen(command, cwd=HTTP if case.suite == "http" else None,
                                  env=dict(os.environ, LC_ALL="C", TD_PERF_DIR=folder),
                                  stdout=subprocess.PIPE, text=True) as child:
                try:
                    for message, key in ((b"enable\n", "after_warmup"), (b"disable\n", "after_loop")):
                        ready, _, _ = select.select([control, child.stdout], [], [], 180)
                        if control not in ready or control.read(32) != message:
                            raise RuntimeError(f"Missing {message!r} for {command}")
                        snapshots[key] = read_memory(child.pid)
                        reply.write(b"ack\n")
                    stdout, _ = child.communicate(timeout=30)
                    if child.returncode:
                        raise RuntimeError(f"{command} failed")
                    case.validate(json.loads(stdout), engine, case.iterations)
                finally:
                    if child.poll() is None:
                        child.kill()
    return dict(command=command, memory_kib=snapshots)


def run_window(case, image, engine, iterations, directory, perf, events=None):
    command = case.command(str(image), engine, iterations)
    if events is None:
        name = "record"
        args = [perf, "record", "-k", "1", "-F", "997", "-e", "cycles:u", "-m", "64",
                "--user-callchains", "--call-graph", "fp", "-o", str(directory / "perf.data")]
        command[1:1] = ["-XX:+PrintNMTStatistics",
                        f"-XX:StartFlightRecording=filename={directory}/process.jfr,settings=profile,dumponexit=true"]
    else:
        name = events[2]
        args = [perf, "stat", "-x,", "-e", ",".join(e + ":u" for e in events)]
        if case.suite != "http":
            command.insert(1, "-XX:-RuntimeJitdump")
    # Do not copy the caller's environment into Flight Recorder.
    with tempfile.TemporaryDirectory() as folder:
        for pipe in ("ctl", "ack"):
            os.mkfifo(Path(folder) / pipe)
        args += ["-D", "-1", f"--control=fifo:{folder}/ctl,{folder}/ack", "--", *command]
        run = checked(args, HTTP if case.suite == "http" else directory,
                      dict(PATH="/usr/bin:/bin", LC_ALL="C", TD_PERF_DIR=folder))
    (directory / f"{name}.log").write_text(run.stdout + "\n" + run.stderr)
    rows = [json.loads(line) for line in run.stdout.splitlines() if line.startswith("{")]
    if len(rows) != 1:
        raise ValueError(f"Missing or duplicate record in {directory}/{name}.log")
    case.validate(rows[0], engine, iterations)
    if events is None:
        if "Native memory tracking" not in run.stdout + run.stderr:
            raise ValueError("Missing native memory report")
        return command
    counts = {}
    for line in run.stderr.splitlines():
        fields = line.split(",")
        if len(fields) >= 5 and fields[2].endswith(":u"):
            if fields[4] != "100.00" or not fields[0].isdigit():
                raise ValueError(f"Unavailable or multiplexed event: {line}")
            counts[fields[2][:-2]] = int(fields[0]) / rows[0]["count"]
    if set(counts) != set(events) or not counts["instructions"] or not counts["cycles"]:
        raise ValueError(run.stderr)
    return counts


def leaf_name(stack):
    # perf may lack the temporary vDSO ELF after capture. Keep those kernel-provided
    # stubs distinct from unresolved image/JIT addresses and preserve the caller.
    leaf = stack[0].split(maxsplit=1)[1]
    if leaf == "[unknown] ([vdso])" and len(stack) > 1:
        return "[vdso] via " + stack[1].split(maxsplit=1)[1].rsplit(" (", 1)[0]
    return leaf.rsplit(" (", 1)[0]


def kernel_samples(flat):
    # Even cycles:u can skid into the kernel. perf script with user call
    # chains attributes those samples to the interrupted application frame.
    return sum(int(n) for n in re.findall(r"^\s*[\d.]+%\s+(\d+)\s+.*?\s\[k\]\s", flat, re.M))


class MissingGuestFrame(ValueError):
    """A compiled guest was expected but absent from the sampled stacks."""


def profile(case, engine, image, iterations, directory, args):
    directory.mkdir(parents=True)
    try:
        return profile_once(case, engine, image, iterations, directory, args)
    except MissingGuestFrame:
        # Host decoding can dominate a short recording. Only retry when perf
        # actually injected JIT code. Keep the original recording for inspection.
        if not any(directory.glob("jitdump/jitted-*.so")):
            raise
        rejected = directory / "missing-guest"
        rejected.mkdir()
        for path in list(directory.iterdir()):
            if path != rejected:
                path.rename(rejected / path.name)
        print(case.name, engine, "retrying guest sampling", iterations * 8, flush=True)
        row = profile_once(case, engine, image, iterations * 8, directory, args)
        row["missing_guest_iterations"] = iterations
        return row


def profile_once(case, engine, image, iterations, directory, args):
    record = run_window(case, image, engine, iterations, directory, args.perf)
    env = dict(os.environ, LC_ALL="C")
    data = "perf.data"
    if list(directory.glob("jitdump/jit-*.dump")):
        checked([args.perf, "inject", "-j", "-i", data, "-o", "jit.data"], directory, env)
        data = "jit.data"
    for name, options in (("flat", ["--no-children", "--show-nr-samples", "--percent-limit", "0", "-g", "none"]),
                          ("calls", ["--children", "--percent-limit", "0.5", "-g", "graph,1,caller"])):
        report = checked([args.perf, "report", "--stdio", "--no-inline",
                          "-i", data, *options], directory, env)
        (directory / f"{name}.txt").write_text(report.stdout)
        if name == "flat":
            kernel = kernel_samples(report.stdout)
        if "# Total Lost Samples: 0" not in report.stdout:
            raise ValueError(f"Check lost samples in {directory}")
    script = checked([args.perf, "script", "--no-inline", "-i", data, "-F", "ip,sym,dso"],
                     directory, env)
    with gzip.open(directory / "stacks.txt.gz", "wt") as stream:
        stream.write(script.stdout)
    stacks = [s.strip().splitlines() for s in re.split(r"\n\s*\n", script.stdout) if s.strip()]
    leaves = collections.Counter(leaf_name(stack) for stack in stacks)
    vdso = sum(n for leaf, n in leaves.items() if leaf.startswith("[vdso] via "))
    unknown = sum(n for leaf, n in leaves.items() if "[unknown]" in leaf)
    guest = sum("jitted-" in frame for stack in stacks for frame in stack)
    if len(stacks) < 100 or unknown > len(stacks) * 0.05 or not any(len(s) > 2 for s in stacks):
        raise ValueError(f"Insufficient stack visibility in {directory}: {len(stacks)} samples, {unknown} unknown")
    if case.args and case.args[-1] in ("peak", "resident", "heap") and not guest:
        raise MissingGuestFrame(f"No compiled guest frames in {directory}")
    jfr = checked([args.jfr, "summary", "process.jfr"], directory, env).stdout
    (directory / "jfr.txt").write_text(jfr)
    if not re.search(r"jdk.NativeMemoryUsagePeak\s+[1-9]", jfr):
        raise ValueError(f"No native memory events in {directory}")
    # Split the hardware counters to avoid multiplexing under the host watchdog.
    counters = [run_window(case, image, engine, case.iterations, directory, args.perf, group)
                for group in (("cycles", "instructions", "branches", "branch-misses"),
                              ("cycles", "instructions", "cache-references", "cache-misses"))]
    return dict(command=record, samples=len(stacks), unknown_leaves=unknown, vdso_by_caller=vdso, guest_frames=guest,
                kernel_samples=kernel, top_leaves=leaves.most_common(10), counters_per_item=counters)


def profile_plan(manifest, records, cells, rss_only=False):
    """Validate every selected fork before starting any diagnostic process."""
    cases = {c["name"]: Case(**c) for c in manifest["cases"]}
    if not cases or len(cases) != len(manifest["cases"]):
        raise ValueError("Missing or duplicate score groups")
    if cells is None:
        # Calibrate each reader independently. A slow interop control can take
        # orders of magnitude longer than a typed read of the same retained row.
        selections = [(c.name, [engine]) for c in cases.values() for engine in c.order(0)]
    else:
        selections = []
        for cell in cells:
            group, _, names = cell.partition("=")
            selections.append((group, names.split(",")))

    elapsed = {}
    for group, engines in selections:
        for engine in engines:
            if group not in cases or engine not in cases[group].order(0):
                raise ValueError(f"Unknown cell {group}={engine}")
            if (group, engine) in elapsed:
                raise ValueError(f"Duplicate cell {group}={engine}")
            elapsed[group, engine] = {}

    forks = manifest["forks"]
    if not elapsed or forks < 1:
        raise ValueError("No scored cells")
    for record in records:
        group, engine = record["group"], record["engine"]
        if (group, engine) not in elapsed:
            if cells is None:
                raise ValueError(f"Unexpected score for {group}={engine}")
            continue
        times = elapsed[group, engine]
        fork = record["fork"]
        if type(fork) is not int or not 0 <= fork < forks or fork in times:
            raise ValueError(f"Invalid or duplicate fork {fork} for {group}={engine}")
        case = cases[group]
        case.validate(record, engine, case.iterations)
        times[fork] = record["elapsed_ns"]
    for (group, engine), times in elapsed.items():
        if len(times) != forks:
            raise ValueError(f"Incomplete scores for {group}={engine}")

    plan = []
    for group, engines in selections:
        case = cases[group]
        iterations = case.iterations
        if not rss_only:
            # Explicitly grouped readers retain the same amount of work.
            fastest = min(statistics.median(elapsed[group, e].values()) for e in engines)
            iterations *= math.ceil(500_000_000 / fastest)
        plan.extend((case, engine, iterations) for engine in engines)
    return plan


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scores", required=True, type=Path)
    parser.add_argument("--images", required=True, type=Path)
    parser.add_argument("--rss-only", action="store_true", help="inspect the original score processes")
    parser.add_argument("--perf", default="perf")
    parser.add_argument("--jfr", default="jfr")
    parser.add_argument("--output", type=Path, required=True)
    selection = parser.add_mutually_exclusive_group(required=True)
    selection.add_argument("--cell", action="append", metavar="GROUP=ENGINE,ENGINE")
    selection.add_argument("--all-cells", action="store_true",
                           help="profile every scored reader with independent calibration")
    args = parser.parse_args()
    manifest = json.loads((args.scores / "manifest.json").read_text())
    if manifest["smoke"] or not (args.scores / "complete.json").is_file():
        parser.error("Choose a complete scored run")
    if manifest["hostname"] != os.uname().nodename:
        parser.error("Profile on the original host")
    with (args.scores / "samples.jsonl").open() as scores:
        try:
            plan = profile_plan(manifest, map(json.loads, scores), args.cell, args.rss_only)
        except ValueError as error:
            parser.error(str(error))
    os.sched_setaffinity(0, {manifest["cpu"]})
    images = {"json": args.images / "json-fixed-profile", "protobuf": args.images / "consumer-fixed-profile",
              "http": HTTP / "target/profile/http-fixed-profile"}
    if args.rss_only:
        images = {"json": args.images / "json-comparison-v3", "protobuf": args.images / "truffledata-consumer",
                  "http": HTTP / "static-only"}
    out = args.output.resolve()
    out.mkdir(parents=True)
    results = {}
    binaries = {}
    for case, engine, iterations in plan:
        image = images[case.suite].resolve()
        if str(image) not in binaries:
            binaries[str(image)] = digest(image)
            if args.rss_only and manifest["sha256"].get(str(image)) != binaries[str(image)]:
                raise ValueError(f"Scored binary mismatch: {image}")
            if case.suite == "http":
                validator = HTTP / "target/release/head-probe" if args.rss_only else image.parent / "release/head-probe"
                checked([validator, "--prepare"], HTTP, os.environ)
        print(case.name, engine, iterations, flush=True)
        directory = out / case.name / engine
        if args.rss_only:
            directory.mkdir(parents=True)
            row = memory_window(case, image, engine)
        else:
            row = profile(case, engine, image, iterations, directory, args)
        (directory / "diagnostics.json").write_text(json.dumps(row, indent=2) + "\n")
        results.setdefault(case.name, {})[engine] = row
    if binaries != {name: digest(Path(name)) for name in binaries}:
        raise ValueError("Profile image changed during capture")
    report = dict(diagnostic_only=True, revision=manifest["revision"], cpu=manifest["cpu"],
                  scores_sha256=digest(args.scores / "samples.jsonl"), binary_sha256=binaries,
                  harness_sha256=digest(Path(__file__)), results=results)
    (out / "profiles.json").write_text(json.dumps(report, indent=2) + "\n")


if __name__ == "__main__":
    main()
