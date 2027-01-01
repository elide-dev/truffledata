"""Measure whole-process peak RSS for fixed work in separate Native Image processes."""

import argparse
import csv
import os
from pathlib import Path
from statistics import median
import subprocess
import sys


def peak(binary, engine, count, isolated):
    # wait4 reports bytes on Darwin and KiB on Linux. Never sum child high-water marks.
    cmd = [binary.resolve(), "-Xmx256m", "svm", "0", ".", "rss", engine, str(count)]
    if isolated:
        cmd = [binary.resolve(), "-Xmx256m", isolated / "fixtures", str(count), engine]
    with subprocess.Popen(cmd) as proc:
        _, status, usage = os.wait4(proc.pid, 0)
        proc.returncode = os.waitstatus_to_exitcode(status)
        if proc.returncode:
            raise subprocess.CalledProcessError(proc.returncode, cmd)
    return usage.ru_maxrss * (1 if sys.platform == "darwin" else 1024)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("image", type=Path)
    parser.add_argument("--baseline", type=Path)
    parser.add_argument(
        "--isolated",
        action="store_true",
        help="image is the output directory of rss_images.py",
    )
    parser.add_argument(
        "--output", type=Path, default=Path("build/serialization-bench/rss.csv")
    )
    args = parser.parse_args()
    if sys.platform not in ("linux", "darwin"):
        parser.error("RSS units are supported on Linux and macOS")
    targets = [
        ("session", args.image, "session"),
        ("plan", args.image, "plan"),
        ("kryo", args.image, "kryo"),
    ]
    if args.isolated:
        if args.baseline:
            parser.error("use --baseline with a shared executable")
        targets = [
            (name, args.image / ("kryo" if engine == "kryo" else "plan"), engine)
            for name, _, engine in targets
        ]
    if args.baseline:
        targets.append(("baseline", args.baseline, "plan"))
    with args.output.open("w") as f:
        writer = csv.writer(f, lineterminator="\n")
        writer.writerow(
            ["engine", "operations_per_case", "fork", "position", "peak_bytes"]
        )
        for count in (1, 1024, 4096, 16384):
            samples = {name: [] for name, _, _ in targets}
            for fork in range(2 * len(targets)):
                for pos in range(len(targets)):
                    name, binary, engine = targets[(fork + pos) % len(targets)]
                    size = peak(
                        binary, engine, count, args.image if args.isolated else None
                    )
                    samples[name].append(size)
                    writer.writerow([name, count, fork, pos, size])
                    f.flush()
            for name, sizes in samples.items():
                print(f"{count:5d} {name:8s} {median(sizes) / 2**20:.2f} MiB")


if __name__ == "__main__":
    main()
