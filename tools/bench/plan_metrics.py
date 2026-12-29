#!/usr/bin/env python3
"""Capture identical SVM workloads locally or publish in-region samples to CodSpeed 5.2."""

import argparse
import csv
import hashlib
import io
import json
import os
import platform
import statistics
import subprocess
from collections import defaultdict
from pathlib import Path

from bench import OUTPUT, ROOT, prepared_manifest, walltime_report, walltime_stats

FORKS = 5
ROUNDS = 7


def inventory():
    names = [c["name"] for c in json.loads((ROOT / "benchmarks/cases.json").read_text())]
    return {
        tuple(name.removeprefix("plan-").split("-", 1))
        for name in names
        if name.startswith("plan-")
    }


def validate(rows, forks):
    expected = {
        (f, s, jit, fork, r)
        for f, s in inventory()
        for jit in ("true", "false")
        for fork in range(forks)
        for r in range(ROUNDS)
    }
    for row in rows:
        cell = (
            row["format"],
            row["stage"],
            row["guest_compiled"],
            int(row["fork"]),
            int(row["round"]),
        )
        if cell not in expected:
            raise ValueError(f"Unexpected or duplicate plan measurement {cell}")
        expected.remove(cell)
        batch_rows = 8192 if row["stage"] == "decode-read" else 65536
        if (
            int(row["rows"]) != batch_rows
            or int(row["elapsed_ns"]) <= 0
            or int(row["heap_bytes"]) < 0
        ):
            raise ValueError(f"Invalid counters for {cell}")
    if expected:
        raise ValueError(f"Missing {len(expected)} plan measurements")


def capture(binary, forks):
    rows = []
    for fork in range(forks):
        modes = ("--aot", "--jit")
        for mode in modes[:: 1 if fork % 2 == 0 else -1]:
            result = subprocess.run([binary, mode], check=True, text=True, stdout=subprocess.PIPE)
            for row in csv.DictReader(io.StringIO(result.stdout)):
                if row["guest_compiled"] != str(mode == "--jit").lower():
                    raise ValueError(f"Unexpected compilation state in {mode}")
                rows.append(dict(fork=fork, **row))
    validate(rows, forks)
    return rows


def hardware_host():
    """Scope the CodSpeed series to one dedicated physical runner."""
    system, arch = platform.system(), platform.machine().lower()
    target = {
        ("Linux", "x86_64"): "linux-amd64",
        ("Linux", "amd64"): "linux-amd64",
        ("Darwin", "arm64"): "macos-arm64",
    }.get((system, arch))
    label = os.environ.get("TD_HWBENCH")
    if not target or label != f"{target}-hwbench":
        raise ValueError(f"Expected a dedicated benchmark host for {system}/{arch}, got {label!r}")
    if system == "Darwin":
        cpu = subprocess.check_output(["sysctl", "-n", "machdep.cpu.brand_string"], text=True).strip()
    else:
        info = Path("/proc/cpuinfo").read_text().splitlines()
        cpu = next((line.partition(":")[2].strip() for line in info if line.startswith("model name")), "")
    runner = os.environ.get("RUNNER_NAME", "").strip()
    cores = os.cpu_count()
    if not runner or not cpu or not cores:
        raise ValueError("Missing runner name, CPU model or CPU count")
    return dict(target=target, runner=runner, cpu=cpu, cores=cores)


def cohort(machine):
    key = hashlib.sha256(json.dumps(machine, sort_keys=True).encode()).hexdigest()[:12]
    return f"{machine['target']}-{key}"


def verify_prepared(machine):
    manifest = json.loads((OUTPUT / "prepared.json").read_text())
    for key, value in prepared_manifest(machine["target"]).items():
        if manifest.get(key) != value:
            raise ValueError(f"Prepared benchmark changed ({key})")
    return manifest


def cases(rows):
    groups = defaultdict(list)
    for row in rows:
        groups[row["format"], row["stage"], row["guest_compiled"]].append(row)
    for (fmt, stage, compiled), samples in groups.items():
        engine = "guest-jit" if compiled == "true" else "native-aot"
        yield engine, f"plan-{fmt}-{stage}", samples


def walltime_results(rows, series=None):
    benchmarks = []
    prefix = f"{series}/" if series else ""
    for engine, name, samples in cases(rows):
        counts = {int(r["rows"]) for r in samples}
        if len(counts) != 1:
            raise ValueError("Row count changed between rounds")
        count = counts.pop()
        elapsed = [int(r["elapsed_ns"]) for r in samples]
        benchmarks.append(
            dict(
                name=name,
                uri=f"benchmarks/cases.json::{prefix}{engine}/{name}[per-row]",
                config={},
                stats=walltime_stats(elapsed, count, 16 * 256),
            )
        )
    return walltime_report(benchmarks)


def hardware_report(rows, machine, manifest):
    """Describe variation between fresh processes, preserving all timed rounds."""
    series = cohort(machine)
    report = dict(
        machine=machine, cohort=series, commit=manifest["commit"],
        plan_binary_sha256=manifest["plan_binary_sha256"], sources_sha256=manifest["sources_sha256"],
        forks=FORKS, rounds_per_fork=ROUNDS, cases=[],
    )
    lines = [
        f"## Native Image plans on `{series}`",
        "",
        f"Each case uses {FORKS} fresh processes with {ROUNDS} rounds each. "
        "The table summarizes process medians. CodSpeed receives every round.",
        "Spread is the increase from fastest to slowest. A flag marks relative median absolute "
        "deviation above 2% or spread above 10%.",
        "",
        "| Case | Engine | Median ns/row | Range ns/row | Relative MAD | Spread | Java heap B/row | Noise |",
        "|---|---|---:|---:|---:|---:|---:|---|",
    ]
    for engine, name, samples in sorted(cases(rows)):
        forks = defaultdict(list)
        for row in samples:
            forks[int(row["fork"])].append(row)

        def medians(metric):
            return [
                statistics.median(int(r[metric]) / int(r["rows"]) for r in forks[i])
                for i in range(FORKS)
            ]

        times = medians("elapsed_ns")
        heap = medians("heap_bytes")
        center = statistics.median(times)
        relative_mad = statistics.median(abs(t - center) for t in times) / center
        low, high = min(times), max(times)
        spread = (high - low) / low
        noisy = relative_mad > 0.02 or spread > 0.10
        report["cases"].append(dict(
            name=name, engine=engine, fork_ns_per_row=times, fork_heap_bytes_per_row=heap,
            median_ns_per_row=center, min_ns_per_row=low, max_ns_per_row=high,
            relative_mad=relative_mad, spread=spread, noisy=noisy,
        ))
        lines.append(
            f"| {name} | {engine} | {center:.2f} | {low:.2f}–{high:.2f} | "
            f"{relative_mad:.2%} | {spread:.2%} | {statistics.median(heap):.2f} | "
            f"{'flagged' if noisy else '—'} |"
        )
    (OUTPUT / "hardware.json").write_text(json.dumps(report, indent=2) + "\n")
    (OUTPUT / "hardware.md").write_text("\n".join(lines) + "\n")


def readme_table(rows):
    """Median of per-process medians, keeping modes and allocation scopes explicit."""
    groups = defaultdict(lambda: defaultdict(list))
    for row in rows:
        key = row["format"], row["stage"], row["guest_compiled"]
        groups[key][row["fork"]].append(row)
    names = {
        "json": "JSON",
        "protobuf": "Protobuf",
        "rkyv": "rkyv",
        "bebop": "Bebop",
        "yaml": "YAML",
        "csv": "CSV",
        "capnp": "Cap’n Proto",
    }
    lines = [
        "| Format | Decode + read, ns/row | Retained read, ns/row | Decode + read, heap B/row | Retained read, heap B/row |",
        "| --- | ---: | ---: | ---: | ---: |",
    ]
    for fmt, title in names.items():
        cells = [title]
        for metric, precision in (("elapsed_ns", 1), ("heap_bytes", 0)):
            for stage in ("decode-read", "retained-read"):
                modes = []
                for compiled in ("false", "true"):
                    samples = groups[fmt, stage, compiled].values()
                    value = statistics.median(
                        statistics.median(int(r[metric]) / int(r["rows"]) for r in fork)
                        for fork in samples
                    )
                    modes.append(f"{value:.{precision}f}")
                cells.append(" / ".join(modes))
        lines.append("| " + " | ".join(cells) + " |")
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["capture", "codspeed", "table"])
    parser.add_argument(
        "--binary", type=Path, default=ROOT / "bazel-bin/benchmarks/plan_measurement"
    )
    parser.add_argument("--rounds", type=Path, help="Existing capture for the README table")
    parser.add_argument("--output", type=Path, default=OUTPUT / "plan-rounds.csv")
    parser.add_argument("--forks", type=int, default=FORKS)
    args = parser.parse_args()
    if args.action == "table":
        if args.rounds is None:
            parser.error("table requires --rounds")
        with args.rounds.open() as source:
            rows = list(csv.DictReader(source))
        validate(rows, args.forks)
        print(readme_table(rows))
        return
    if args.forks <= 0:
        parser.error("--forks must be positive")
    if args.action == "codspeed":
        if os.environ.get("CODSPEED_RUNNER_MODE") != "walltime":
            raise ValueError("Expected CodSpeed walltime runner")
        if args.forks != FORKS:
            parser.error(f"CodSpeed requires {FORKS} fresh processes per case")
        target = Path(os.environ["CODSPEED_PROFILE_FOLDER"]) / "results"
        args.binary = OUTPUT / "plan_measurement"
        machine = hardware_host()
        manifest = verify_prepared(machine)
    rows = capture(args.binary, args.forks)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open("w") as out:
        writer = csv.DictWriter(out, rows[0], lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)
    if args.action == "codspeed":
        hardware_report(rows, machine, manifest)
        target.mkdir(parents=True, exist_ok=True)
        result = walltime_results(rows, cohort(machine))
        (target / f"{os.getpid()}.json").write_text(json.dumps(result) + "\n")


if __name__ == "__main__":
    main()
