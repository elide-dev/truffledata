"""Validate and summarize the fixed-work RSS and paired allocation captures."""

import argparse
import csv
from pathlib import Path
from statistics import median

from run import JAVA_SHAPES, read_samples


def rss(path, names):
    counts = (1, 1024, 4096, 16384)
    samples = {}
    with path.open() as f:
        for row in csv.DictReader(f):
            count, fork, pos, peak = (
                int(row[k])
                for k in ("operations_per_case", "fork", "position", "peak_bytes")
            )
            name = row["engine"]
            key = count, fork, name
            if (
                key in samples
                or peak <= 0
                or pos != (names.index(name) - fork) % len(names)
            ):
                raise ValueError(f"Invalid RSS sample {row}")
            samples[key] = peak
    forks = range(2 * len(names))
    if samples.keys() != {(c, i, n) for c in counts for i in forks for n in names}:
        raise ValueError(f"Incomplete RSS samples in {path}")
    print("| Repetitions per case | " + " | ".join(names) + " |")
    print("| ---: |" + " ---: |" * len(names))
    for count in counts:
        peaks = [median(samples[count, f, n] for f in forks) for n in names]
        print(f"| {count:,} | " + " | ".join(f"{n / 2**20:.2f}" for n in peaks) + " |")


def speed(left, right):
    ratios = {key: right[key][0] / left[key][0] for key in left}
    forks = [median(ratios[i, j] for j in range(8)) for i in range(3)]
    return f"{median(ratios.values()):.2f} ({min(forks):.2f}–{max(forks):.2f})"


def stats(results):
    times, allocations = zip(*results.values())
    return f"{median(times):,.0f} / {median(allocations):,.0f}"


def report(directory):
    print("### Separate images, peak MiB\n")
    names = ("session", "plan", "kryo")
    rss(directory / "isolated.csv", names)
    print("\n### Shared benchmark executable, peak MiB\n")
    rss(directory / "shared.csv", (*names, "baseline"))
    before, sizes = read_samples(
        directory / "before", peers=("kryo",), runtimes=("svm",)
    )
    data, current = read_samples(directory, peers=("session", "kryo", "smallrye"))
    if sizes != current:
        raise ValueError("Wire sizes changed")
    for runtime in ("svm", "jvm"):
        print(f"\n### {runtime.upper()} time and allocation\n")
        print(
            "| Case | Operation | "
            + ("Before | " if runtime == "svm" else "")
            + "Plan | Session | Kryo | SmallRye | Kryo / plan | Kryo / session |"
        )
        print("| --- | --- |" + " ---: |" * (7 if runtime == "svm" else 6))
        for shape in JAVA_SHAPES:
            for op in ("decode", "encode"):
                key = runtime, "java", shape, op
                plan, session, kryo, sr = [
                    data[key + (e,)] for e in ("plan", "session", "kryo", "smallrye")
                ]
                values = [stats(before[key + ("plan",)])] if runtime == "svm" else []
                values.extend(map(stats, (plan, session, kryo, sr)))
                values.extend((speed(plan, kryo), speed(session, kryo)))
                print(f"| {shape} | {op} | " + " | ".join(values) + " |")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("directory", type=Path)
    report(parser.parse_args().directory)
