#!/usr/bin/env python3
"""Rebuild paired.tsv from the eleven captures. Use --check to verify it without writing."""
import argparse
import gzip
import hashlib
import json
from pathlib import Path
from statistics import median


ROOT = Path(__file__).resolve().parent
CAPTURES = ("scan/linux-amd64", "scan/fresh", "scan/macos-arm64", "linux-amd64", "macos-arm64",
            "unpinned/linux-amd64", "unpinned/macos-arm64",
            "combined/linux-amd64", "combined/macos-arm64",
            "confirm/linux-amd64", "confirm/macos-arm64")
METRICS = ("ns_per_item", "instructions_per_item", "peak_rss_kib")
# Stage, batches, items per batch, checksum and readers from arena_pair.py and fixed_work.py.
CASES = (
    ("ingest", 4096, 32, 38219, ("projected", "static")),
    ("peak", 16384, 32, 38219, ("projected",)),
    ("plan-open", 32768, 1, 1007, ("static", "runtime-plan")),
)


def report(capture, root=ROOT):
    folder = root / capture / "arena-pair"
    phase = capture.split("/")[0]
    unpinned = phase in ("unpinned", "confirm")
    driver = (root / phase if unpinned else root) / "arena_pair.py"
    cases = CASES
    if phase == "confirm":
        cases = (("ingest", 16384, 32, 38219, ("projected",)),
                 ("plan-open", 131072, 1, 1007, ("static",)))
    before = ("ee03063f7e568edf0a7f07f2adf8c1911ac547a4" if unpinned
              else "ee3687c9363600cb3457d06d4da6a08fd6ed00fe")
    manifest = json.loads((folder / "manifest.json").read_bytes())
    complete = json.loads((folder / "complete.json").read_bytes())
    raw = gzip.decompress((folder / "samples.jsonl.gz").read_bytes())
    if capture.startswith("scan/"):
        revision = "3c5a6d36d0455a86d8757a0b7bf5a0ef27052a54"
    elif phase in ("unpinned", "combined", "confirm"):
        revision = "2cdd94ca9eb53e91c64ee4caa132cdfccf27fd84"
    else:
        revision = "ee03063f7e568edf0a7f07f2adf8c1911ac547a4"
    if (manifest["revision"] != revision or manifest["before"] != before or manifest["smoke"]
            or manifest["forks"] != (8 if phase == "confirm" else 4)
            or len(manifest["cases"]) != len(cases)
            or complete["finished"] < manifest["started"]
            or hashlib.sha256(raw).hexdigest() != manifest["samples_sha256"]
            or hashlib.sha256(driver.read_bytes()).hexdigest() != manifest["sha256"]["arena_pair.py"]):
        raise ValueError(f"{capture}: incomplete capture or digest mismatch")
    image = "json-comparison-macos" if capture.endswith("macos-arm64") else "json-comparison-v3"
    samples = iter(json.loads(line) for line in raw.splitlines())
    for case, (stage, batches, width, checksum, readers) in zip(manifest["cases"], cases):
        group = "json-generic-" + stage
        candidates = ["simdjson-generic-" + reader for reader in readers]
        controls = [engine + "-before" for engine in candidates]
        if case != dict(suite="json", name=group, args=[stage], iterations=batches,
                        checksum=checksum, candidates=candidates, rivals=controls):
            raise ValueError(f"{capture}: unexpected workload for {group}")
        forks = []
        engines = candidates + controls
        for fork in range(manifest["forks"]):
            # Replay the driver rotation so missing, duplicate and reordered pairs all fail.
            start = (fork // 2) % len(engines)
            order = engines[start:] + engines[:start]
            if fork % 2:
                order.reverse()
            rows = {}
            for label in order:
                row = next(samples, None)
                path = ("images/" if label in controls else "after/") + image
                command = [path, "-Xmx1g", label.removesuffix("-before"), stage, "fixed", str(batches)]
                expected = dict(suite="json", group=group, case=group, fork=fork, engine=label,
                                command=command, count=batches * width, checksum=checksum)
                if (not row or path not in manifest["sha256"]
                        or any(row[k] != v for k, v in expected.items())
                        or any(type(row[k]) is not int or row[k] <= 0
                               for k in ("elapsed_ns", "instructions", "peak_rss_kib"))
                        or row["ns_per_item"] != row["elapsed_ns"] / row["count"]
                        or row["instructions_per_item"] != row["instructions"] / row["count"]):
                    raise ValueError(f"{capture}: invalid {group} fork {fork} reader {label}")
                rows[label] = row
            forks.append(rows)
        for engine in candidates:
            for metric in METRICS:
                before = [rows[engine + "-before"][metric] for rows in forks]
                after = [rows[engine][metric] for rows in forks]
                ratios = [a / b for a, b in zip(after, before)]
                changes = [f"{(stat(ratios) - 1) * 100:+.2f}" for stat in (median, min, max)]
                yield "\t".join([capture, group, engine, metric,
                                 f"{median(before):.2f}", f"{median(after):.2f}", *changes])
    if next(samples, None) is not None:
        raise ValueError(f"{capture}: unexpected extra samples")


def check_images():
    # Check that every comparison of the same revision used the identical image.
    images = {}
    for capture in CAPTURES:
        folder = ROOT / capture
        manifest = json.loads((folder / "arena-pair/manifest.json").read_bytes())
        arch = "macos-arm64" if capture.endswith("macos-arm64") else "linux-amd64"
        image = "json-comparison-macos" if arch == "macos-arm64" else "json-comparison-v3"
        for role, subdir in (("before", "images"), ("revision", "after")):
            key = (arch, manifest[role])
            digest = manifest["sha256"][f"{subdir}/{image}"]
            if images.setdefault(key, digest) != digest:
                raise ValueError(f"{capture}: changed binary for {key}")
        if capture in ("linux-amd64", "macos-arm64", "unpinned/linux-amd64", "unpinned/macos-arm64"):
            profiles = json.loads(gzip.decompress((folder / "profiles.json.gz").read_bytes()))
            if (not profiles["diagnostic_only"] or profiles["revision"] != manifest["revision"]
                    or profiles["scores_sha256"] != manifest["original_samples_sha256"]):
                raise ValueError(f"{capture}: mismatched profiles")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    header = ("capture\tgroup\tengine\tmetric\tbefore_median\tafter_median\t"
              "paired_median_pct\tpaired_min_pct\tpaired_max_pct")
    check_images()
    rows = [line for capture in CAPTURES for line in report(capture)]
    data = ("\n".join([header, *rows]) + "\n").encode()
    path = ROOT / "paired.tsv"
    if args.check:
        if path.read_bytes() != data:
            raise SystemExit("paired.tsv differs from the captured samples")
    else:
        path.write_bytes(data)


if __name__ == "__main__":
    main()
