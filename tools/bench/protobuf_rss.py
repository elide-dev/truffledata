#!/usr/bin/env python3
"""Repeat the Linux protobuf comparison on fresh tmpfs copies of the same Native Images."""

import argparse
import contextlib
import csv
import json
import os
from pathlib import Path
import shutil
import statistics
import subprocess
import sys
import tempfile

from fixed_work import Case, digest

HERE = Path(__file__).resolve().parent
IMAGES = ("truffledata-consumer", "consumer-fixed-profile")


def margins(manifest, records):
    """Report the smallest lead against any control and the spread across all forks in KiB."""
    if manifest["smoke"] or manifest["forks"] < 1:
        raise ValueError("Expected scored forks")
    rows = iter(records)
    for meta in manifest["cases"]:
        case = Case(**meta)
        if case.suite != "protobuf" or len(case.candidates) != 1 or not case.rivals:
            raise ValueError("Expected a protobuf confirmation")
        reader, = case.candidates
        peaks, leads = [], []
        for fork in range(manifest["forks"]):
            rss = {}
            for engine in case.order(fork):
                row = next(rows, None)
                if row is None or (row["group"], row["fork"], row["engine"]) != (case.name, fork, engine):
                    raise ValueError(f"Unexpected score order at {case.name}/{fork}/{engine}")
                case.validate(row, engine, case.iterations)
                rss[engine] = row["peak_rss_kib"]
                if rss[engine] <= 0:
                    raise ValueError("Missing peak RSS")
            peaks.append(rss[reader])
            leads.append(min(rss[r] for r in case.rivals) - rss[reader])
        yield (case.name, reader, min(peaks), statistics.median(peaks), max(peaks),
               min(leads), statistics.median(leads), sum(x > 0 for x in leads), len(leads))
    if next(rows, None) is not None:
        raise ValueError("Unexpected extra scores")


def stage(source, target, hashes):
    if subprocess.check_output(["stat", "-f", "-c", "%T", target], text=True).strip() != "tmpfs":
        raise ValueError(f"Choose an executable tmpfs mount for staging: {target}")
    for name in IMAGES:
        dest = target / name
        shutil.copyfile(source / name, dest)
        dest.chmod(0o500)
        if digest(dest) != hashes[name]:
            raise ValueError(f"Image changed during staging: {name}")
        if not os.access(dest, os.X_OK):
            raise ValueError(f"Execution unavailable on {target}. Choose an executable tmpfs mount.")


def capture(args):
    hashes = {name: digest(args.images / name) for name in IMAGES}
    args.output.mkdir(parents=True, exist_ok=False)
    runs = []
    with contextlib.ExitStack() as cleanup:
        # Keep each private copy alive for its own RSS and profile replays. All
        # score runs finish before any diagnostic images or reporters execute.
        for index in range(args.replicas):
            images = Path(cleanup.enter_context(tempfile.TemporaryDirectory(
                dir=args.tmpfs, prefix="td-fixed."))).resolve()
            stage(args.images, images, hashes)
            out = args.output / f"run-{index + 1}"
            out.mkdir()
            receipt = dict(filesystem="tmpfs", images=str(images), sha256=hashes)
            (out / "staging.json").write_text(json.dumps(receipt, indent=2) + "\n")
            common = ["--images", str(images), "--perf", args.perf]
            bench = [sys.executable, HERE / "fixed_work.py", *common, "--cpu", str(args.cpu),
                     "--revision", args.revision, "--protobuf-confirmation", "--forks", "8"]
            subprocess.run([*bench, "--smoke", "--output", out / "smoke"], check=True)
            scores = out / "main"
            subprocess.run([*bench, "--output", scores], check=True)
            runs.append((out, images, common))
        for out, images, common in runs:
            scores = out / "main"
            profile = [sys.executable, HERE / "fixed_profile.py", *common, "--scores", scores,
                       "--all-cells", "--jfr", args.jfr]
            subprocess.run([*profile, "--rss-only", "--output", out / "rss"], check=True)
            subprocess.run([*profile, "--output", out / "profiles"], check=True)
            if any(digest(images / name) != hashes[name] for name in IMAGES):
                raise ValueError(f"Staged binary changed during capture: {images}")
    with (args.output / "rss.tsv").open("x") as stream:
        writer = csv.writer(stream, delimiter="\t", lineterminator="\n")
        writer.writerow(["run", "group", "reader", "min_kib", "median_kib", "max_kib",
                         "min_lead_kib", "median_lead_kib", "wins", "forks"])
        for out, _, _ in runs:
            manifest = json.loads((out / "main/manifest.json").read_text())
            with (out / "main/samples.jsonl").open() as samples:
                for row in margins(manifest, map(json.loads, samples)):
                    writer.writerow([out.name, *row])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--images", type=Path, required=True)
    parser.add_argument("--revision", required=True)
    parser.add_argument("--cpu", type=int, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--perf", default="perf")
    parser.add_argument("--jfr", default="jfr")
    parser.add_argument("--replicas", type=int, default=2)
    parser.add_argument("--tmpfs", type=Path, default=Path("/dev/shm"))
    args = parser.parse_args()
    if args.replicas < 2:
        parser.error("Use at least two independent copies for a consistency check")
    capture(args)
