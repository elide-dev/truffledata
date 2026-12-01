#!/usr/bin/env python3
"""Capture identical SVM workloads locally or publish in-region samples to CodSpeed 5.2."""

import argparse
import csv
import io
import json
import os
import statistics
import subprocess
from collections import defaultdict
from pathlib import Path

from bench import OUTPUT, ROOT, digest, inputs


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
        for r in range(7)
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


def walltime_results(rows):
    groups = defaultdict(list)
    for row in rows:
        groups[row["format"], row["stage"], row["guest_compiled"]].append(row)
    benchmarks = []
    for (fmt, stage, compiled), samples in groups.items():
        counts = {int(r["rows"]) for r in samples}
        if len(counts) != 1:
            raise ValueError("Row count changed between rounds")
        count = counts.pop()
        elapsed = [int(r["elapsed_ns"]) for r in samples]
        ns = [t / count for t in elapsed]
        mean, sd = statistics.mean(ns), statistics.stdev(ns)
        q1, med, q3 = statistics.quantiles(ns, method="inclusive")
        iqr = q3 - q1
        engine = "guest-jit" if compiled == "true" else "native-aot"
        name = f"plan-{fmt}-{stage}"
        benchmarks.append(
            dict(
                name=name,
                uri=f"benchmarks/cases.json::{engine}/{name}[per-row]",
                config={},
                stats=dict(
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
                    warmup_iters=16 * 256,
                ),
            )
        )
    return dict(
        creator=dict(name="truffledata-native", version="1.0.0", pid=os.getpid()),
        instrument=dict(type="walltime"),
        benchmarks=benchmarks,
    )


FORMAT_NAMES = {
    "json": "JSON",
    "protobuf": "Protobuf",
    "rkyv": "rkyv",
    "bebop": "Bebop",
    "yaml": "YAML",
    "csv": "CSV",
    "capnp": "Cap’n Proto",
}


def fork_medians(rows):
    """Group per-row metrics by format, stage and compilation state, one median per fork."""
    groups = defaultdict(lambda: defaultdict(list))
    for row in rows:
        for metric in ("elapsed_ns", "heap_bytes"):
            key = row["format"], row["stage"], row["guest_compiled"], metric
            groups[key][row["fork"]].append(int(row[metric]) / int(row["rows"]))
    return {key: [statistics.median(values) for values in forks.values()]
            for key, forks in groups.items()}


def readme_table(rows):
    medians = fork_medians(rows)
    lines = [
        "| Format | Decode + read, ns/row | Retained read, ns/row | Decode + read, heap B/row | Retained read, heap B/row |",
        "| --- | ---: | ---: | ---: | ---: |",
    ]
    for fmt, title in FORMAT_NAMES.items():
        cells = [title]
        for metric, precision in (("elapsed_ns", 1), ("heap_bytes", 0)):
            for stage in ("decode-read", "retained-read"):
                modes = []
                for compiled in ("false", "true"):
                    value = statistics.median(medians[fmt, stage, compiled, metric])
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
    parser.add_argument("--forks", type=int, default=5)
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
        args.binary = OUTPUT / "plan_measurement"
        manifest = json.loads((OUTPUT / "prepared.json").read_text())
        if (
            digest(args.binary) != manifest["plan_binary_sha256"]
            or inputs() != manifest["sources_sha256"]
        ):
            raise ValueError("Prepared benchmark changed")
    rows = capture(args.binary, args.forks)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open("w") as out:
        writer = csv.DictWriter(out, rows[0], lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)
    if args.action == "codspeed":
        target = Path(os.environ["CODSPEED_PROFILE_FOLDER"]) / "results"
        target.mkdir(parents=True, exist_ok=True)
        (target / f"{os.getpid()}.json").write_text(json.dumps(walltime_results(rows)) + "\n")


if __name__ == "__main__":
    main()
