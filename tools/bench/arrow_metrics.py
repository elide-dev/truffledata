#!/usr/bin/env python3
"""Run the checked Arrow pair driver under codspeed run -m walltime --skip-upload."""

import argparse
import json
import os
from pathlib import Path
import runpy

from bench import ROOT, walltime_report, walltime_stats


def walltime_results(report):
    """Expose individual engine windows per stream. Keep paired ratios in the raw report."""
    mode = report["stock_validation"]
    if mode not in ("default", "full") or report["smoke"] or not report["results"]:
        raise ValueError("Expected a timed Arrow comparison")
    benchmarks = {}
    for item in report["results"]:
        for stage in ("decode", "scan", "encode"):
            pairs = item["stages"][stage]["pairs"]
            for engine in ("td", "stock"):
                name = f"arrow-{mode}-{item['fixture']}-{stage}-{engine}[rows={item['rows']}]"
                samples = [pair[engine] for pair in pairs]
                counts = {sample["iterations"] for sample in samples}
                if name in benchmarks or len(counts) != 1 or min(counts) <= 0:
                    raise ValueError(f"Duplicate or inconsistent measurement {name}")
                count = counts.pop()
                elapsed = [ns for sample in samples for ns in sample["elapsed_ns"]]
                benchmarks[name] = dict(
                    name=name,
                    uri=f"benchmarks/comparison/arrow/pair.py::native-aot/{name}",
                    config={},
                    stats=walltime_stats(elapsed, count, 3 * count),
                )
    return walltime_report(list(benchmarks.values()))


def main():
    parser = argparse.ArgumentParser(add_help=False, allow_abbrev=False)
    parser.add_argument("--output", type=Path, required=True)
    args, _ = parser.parse_known_args()
    if os.environ.get("CODSPEED_RUNNER_MODE") != "walltime":
        raise ValueError("Expected CodSpeed walltime runner")
    target = Path(os.environ["CODSPEED_PROFILE_FOLDER"]) / "results"
    # Forward the complete original argv to the comparison, including cross-reads and RSS.
    runpy.run_path(str(ROOT / "benchmarks/comparison/arrow/pair.py"), run_name="__main__")
    results = walltime_results(json.loads(args.output.read_text()))
    target.mkdir(parents=True, exist_ok=True)
    (target / f"{os.getpid()}.json").write_text(json.dumps(results) + "\n")


if __name__ == "__main__":
    main()
