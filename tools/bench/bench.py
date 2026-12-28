#!/usr/bin/env python3
"""Build with Bazel/RBE, measure locally under CodSpeed, fail on incomplete regions."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import statistics
import subprocess

ROOT = Path(__file__).resolve().parents[2]
OUTPUT = ROOT / "build/simulation"


def run(*args, **kwargs):
    return subprocess.run(*args, cwd=ROOT, check=True, **kwargs)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def walltime_stats(elapsed, count, warmup):
    """Normalize measured window durations to one unit of work for CodSpeed."""
    ns = [t / count for t in elapsed]
    mean, sd = statistics.mean(ns), statistics.stdev(ns)
    q1, med, q3 = statistics.quantiles(ns, method="inclusive")
    iqr = q3 - q1
    return dict(
        min_ns=min(ns),
        max_ns=max(ns),
        mean_ns=mean,
        stdev_ns=sd,
        q1_ns=q1,
        median_ns=med,
        q3_ns=q3,
        rounds=len(ns),
        total_time=sum(elapsed) / 1e9,
        iqr_outlier_rounds=sum(v < q1 - 1.5 * iqr or v > q3 + 1.5 * iqr for v in ns),
        stdev_outlier_rounds=sum(abs(v - mean) > 2 * sd for v in ns),
        iter_per_round=count,
        warmup_iters=warmup,
    )


def walltime_report(benchmarks):
    return dict(
        creator=dict(name="truffledata-native", version="1.0.0", pid=os.getpid()),
        instrument=dict(type="walltime"),
        benchmarks=benchmarks,
    )


def inputs():
    names = run(["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard", "--",
                 "MODULE.bazel", "MODULE.bazel.lock", "maven_install.json", ".bazelversion", ".bazeliskrc", ".bazelrc",
                 "bazel", "core", "jdbc", "json", "yaml", "csv", "bebop", "capnp", "rkyv", "arrow", "tape", "Cargo.toml", "Cargo.lock", "Cargo.Bazel.lock", "protobuf", "protobuf-runtime", "benchmarks", "tools/bench"],
                capture_output=True).stdout.split(b"\0")
    result = hashlib.sha256()
    for name in sorted(set(names) - {b""}):
        path = ROOT / os.fsdecode(name)
        if path.is_file():
            result.update(name + b"\0" + path.read_bytes() + b"\0")
    return result.hexdigest()


def instructions(folder, uri):
    """Ignore startup/warmup/shutdown; demand one positive measured region."""
    matches = []
    for path in folder.glob("*.out"):
        selected = False
        events = []
        for line in path.read_text().splitlines():
            if line.startswith("part:"):
                selected = False
            elif line.startswith("desc: Trigger:"):
                selected = line == f"desc: Trigger: Client Request: {uri}"
            elif line.startswith("events:"):
                events = line.split()[1:]
            elif selected and line.startswith("totals:"):
                values = list(map(int, line.split()[1:]))
                if len(values) != len(events) or "Ir" not in events:
                    raise ValueError("Malformed instruction counters")
                matches.append(dict(zip(events, values))["Ir"])
    if len(matches) != 1 or matches[0] <= 0:
        raise ValueError(f"Expected one positive instruction count for {uri}; got {matches}")
    return matches[0]


def memory_config(binary, cases):
    """Use CodSpeed's process harness for the static-plan and Arrow workloads."""
    return {"benchmarks": [
        {"name": "process-" + case["name"], "exec": f"{binary} --process {case['name']}"}
        for case in cases if case["name"].startswith(("plan-", "arrow-"))
    ]}


def prepare():
    OUTPUT.mkdir(parents=True, exist_ok=True)
    (OUTPUT / "prepared.json").unlink(missing_ok=True)
    source_digest = inputs()
    labels = ["//benchmarks:simulation", "//benchmarks:native_debug", "//benchmarks:plans_native"]
    run(["bazel", "build", *labels])
    result = run(["bazel", "cquery", "set(" + " ".join(labels) + ")", "--output=files"],
                 capture_output=True, text=True)
    for name in result.stdout.splitlines():
        source = ROOT / name
        shutil.copy2(source, OUTPUT / source.name)
    binary = OUTPUT / "truffledata-simulation"
    if not binary.is_file():
        raise ValueError("Bazel did not produce simulation binary")
    binary.chmod(0o755)
    (OUTPUT / "plan_measurement").chmod(0o755)
    if inputs() != source_digest:
        raise ValueError("Inputs changed during native build; prepare again")
    manifest = {"sources_sha256": source_digest, "binary_sha256": digest(binary),
                "plan_binary_sha256": digest(OUTPUT / "plan_measurement"),
                "cases_sha256": digest(ROOT / "benchmarks/cases.json"),
                "commit": run(["git", "rev-parse", "HEAD"], capture_output=True, text=True).stdout.strip(),
                "platform": "linux-amd64", "mode": "native-aot", "build_system": "bazel"}
    (OUTPUT / "prepared.json").write_text(json.dumps(manifest, indent=2) + "\n")

    # Preserve the existing config path for the process-level memory lane.
    cases = json.loads((ROOT / "benchmarks/cases.json").read_text())
    config = memory_config(binary, cases)
    (OUTPUT / "plan-memory.yml").write_text(json.dumps(config, indent=2) + "\n")


def execute(smoke):
    if platform.system() != "Linux" or platform.machine() not in ("x86_64", "amd64"):
        raise ValueError("Simulation image requires Linux x86_64")
    binary = OUTPUT / "truffledata-simulation"
    manifest = json.loads((OUTPUT / "prepared.json").read_text())
    if inputs() != manifest["sources_sha256"] or digest(binary) != manifest["binary_sha256"] or digest(ROOT / "benchmarks/cases.json") != manifest["cases_sha256"]:
        raise ValueError("Prepared benchmark changed; prepare again")
    env = dict(os.environ)
    if smoke:
        run([str(binary), "--smoke"], env=env, timeout=300)
        run([str(binary), "--process", "plan-json-decode-read"], env=env, timeout=300)
        run([str(binary), "--process", "arrow-mixed-scan"], env=env, timeout=300)
        run([str(binary), "batch-required-sum"], env=env, timeout=300)
        rejected = subprocess.run([str(binary), "batch-required-sum"], cwd=ROOT,
                                  env={**env, "TRUFFLEDATA_REQUIRE_CODSPEED": "1"},
                                  capture_output=True, text=True, timeout=300)
        if rejected.returncode == 0 or "CodSpeed hook failed" not in rejected.stderr:
            raise ValueError("Native hooks did not reject uninstrumented measurement")
        return
    if env.get("CODSPEED_RUNNER_MODE") not in ("simulation", "instrumentation") or not env.get("CODSPEED_PROFILE_FOLDER"):
        raise ValueError("Expected matching CodSpeed runner mode and profile folder")
    env["TRUFFLEDATA_REQUIRE_CODSPEED"] = "1"
    cases = json.loads((ROOT / "benchmarks/cases.json").read_text())
    summaries = {}
    for case in cases:
        name = case["name"]
        uri = f"benchmarks/cases.json::native-aot/{name}[rows=256,iterations=8]"
        with (OUTPUT / f"{name}.log").open("w") as log:
            run([str(binary), name], env=env, stdout=log, stderr=subprocess.STDOUT, timeout=300)
        rows = [json.loads(line) for line in (OUTPUT / f"{name}.log").read_text().splitlines() if line.startswith("{")]
        if len(rows) != 1 or rows[0] != {"case": name, "rows": 256, "iterations": 8, "checksum": case["checksum"]}:
            raise ValueError(f"Missing/mismatched correctness result: {name}: {rows}")
        count = instructions(Path(env["CODSPEED_PROFILE_FOLDER"]), uri)
        summaries[uri] = {"instructions": count, "instructions_per_row": count / (256 * 8), **rows[0]}
        print(f"{name}: {count} instructions ({count / (256 * 8):.2f}/row)", flush=True)
    (OUTPUT / "results.json").write_text(json.dumps(summaries, indent=2) + "\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["prepare", "smoke", "run"])
    args = parser.parse_args()
    if args.action == "prepare":
        prepare()
    else:
        execute(args.action == "smoke")
