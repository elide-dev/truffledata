#!/usr/bin/env python3
"""Paired Linux Native Image comparisons with a gated hardware instruction counter."""

import argparse
import csv
from dataclasses import asdict, dataclass, replace
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import statistics
import subprocess
import tempfile
import time


ROOT = Path(__file__).resolve().parents[2]
HTTP = ROOT / "benchmarks/http"
METRICS = ("ns_per_item", "instructions_per_item", "peak_rss_kib")


@dataclass(frozen=True)
class Case:
    suite: str
    name: str
    args: tuple
    iterations: int  # batches of 32 for JSON and protobuf, individual replays for HTTP
    checksum: int  # per batch, or per replay for HTTP
    candidates: tuple
    rivals: tuple

    def order(self, fork):
        engines = self.candidates + self.rivals
        offset = (fork // 2) % len(engines)
        rotated = engines[offset:] + engines[:offset]
        return rotated[::-1] if fork % 2 else rotated

    def command(self, image, engine, n):
        if self.suite == "http":
            return [image, self.name, engine, str(n)]
        return [image, "-Xmx1g", engine, *self.args, "fixed", str(n)]

    def validate(self, record, engine, n):
        if self.suite == "http":
            checksum = (self.checksum * n + 2**63) % 2**64 - 2**63
            label, count = self.name, n
        else:
            checksum = self.checksum
            count = n if self.args[-1] == "plan-open" else n * 32
            label = "-".join(self.args) if self.suite == "protobuf" else self.name
            if self.name == "ndjson":
                label = "json-generic-ingest"
        expected = dict(case=label, engine=engine, count=count, checksum=checksum)
        if (any(record.get(k) != v for k, v in expected.items())
                or type(record.get("elapsed_ns")) is not int or record["elapsed_ns"] <= 0):
            raise ValueError(f"Expected {expected}, got {record}")


def matrix():
    trees = ("gson-tree", "jackson-tree", "fastjson2-tree", "dsljson-map", "jsoniter-any")
    mixed = ("simdjson-generic-interop", "simdjson-snapshot", "simdjson-generic-java",
             "simdjson-generic-projected", "simdjson-generic-projected-host",
             "simdjson-generic-static", "simdjson-generic-runtime-plan",
             "simdjson-generic-guest")
    for stage in ("ingest", "peak"):
        ingest = stage == "ingest"
        yield Case("json", "json-scalar-" + stage, (stage,), 8192 if ingest else 32768, 35984,
                   ("simdjson-typed", "simdjson-specialized", "simdjson-static"), ("gson-stream",))
        extra = ("simdjson-generic-projected-runtime", "simdjson-generic-borrowed", "simdjson-generic-prepared",
                 "simdjson-generic-prepared-borrowed", "simdjson-session-java",
                 "simdjson-session-truffle") if ingest else ()
        yield Case("json", "json-generic-" + stage, (stage,), 4096 if ingest else 16384, 38219,
                   mixed + extra, trees + (("jackson-stream", "simdjson-java") if ingest else ()))
    # Separate bind + one validated read from the repeated, already-bound workload.
    yield Case("json", "json-generic-plan-open", ("plan-open",), 8192, 1007,
               ("simdjson-generic-static",), ("simdjson-generic-runtime-plan",))
    yield Case("protobuf", "full-plan-open", ("full", "plan-open"), 8192, 285,
               ("generated-static",), ("generated-owned",))
    yield Case("json", "ndjson", ("ingest",), 4096, 38219,
               ("simdjson-stream-java", "simdjson-stream-interop"), ("gson-stream-lines",))
    yield Case("json", "json-numeric-ingest", ("ingest",), 256, -2150921114,
               ("simdjson-numeric-interop",),
               ("gson-numeric", "jackson-numeric", "fastjson2-numeric", "fastjson2-numeric-double"))
    yield Case("json", "json-numeric-all-ingest", ("ingest",), 256, -188991247386,
               ("simdjson-numeric-all",), ("fastjson2-numeric-double-all", "jackson-numeric-all"))

    owned = ("generated-owned", "generated-static", "slab")
    typed = ("generated-getters", "generated-host")
    for mode, checksum, batches, stages in (
        ("full", 18494, 8192, ("decode", "resident", "heap", "interpret", "peak")),
        ("sparse", 3860, 8192, ("resident", "heap")),
        ("holdout", 129642, 2048, ("resident",)),
        ("holdout-sparse", 10371, 2048, ("resident",)),
        ("large", 1717025862, 32, ("decode", "resident")),
    ):
        for stage in stages:
            read = stage in ("interpret", "peak")
            td = owned if stage == "decode" else owned + typed
            if not read and stage != "heap":
                td += ("slab-session",)
            if mode.endswith("sparse"):
                td += ("slab-projected", "slab-lazy")
                if stage != "heap":
                    td += ("slab-session-projected",)
            yield Case("protobuf", mode + "-" + stage, (mode, stage), batches, checksum,
                       td, ("stock", "stock-interop") if read else ("stock",))
    for encoding, sums in (("ascii", (2815, 10495, 133375)), ("utf8", (2559, 6399, 67839))):
        for size, checksum in zip((16, 256, 4096), sums):
            mode = f"text-{encoding}-{size}"
            yield Case("protobuf", mode + "-resident", (mode, "resident"),
                       1024 if size == 4096 else 4096, checksum, owned + typed + ("slab-session",), ("stock",))

    # Nonperiodic control with the same scalar widths, byte count and checksum
    # as text-utf8-4096. Compare every reader on the same varied field.
    yield Case("protobuf", "text-varied-4096-resident", ("text-varied-4096", "resident"),
               1024, 67839, owned + typed + ("slab-session",), ("stock",))

    requests = ("incremental", "reparse", "httparse", "inc25", "re24")
    for name, length, replays in (("get", 60, 1000000), ("post", 212, 500000),
                                  ("headers", 1817, 100000), ("cookie", 4145, 200000),
                                  ("response", 106, 500000), ("large", 1821, 100000)):
        for step in (length, 32, 8):
            n = replays if step == length else min(replays, 20000 if length > 1000 else 200000)
            yield Case("http", f"{name}-{step}", (), n, 0, ("batch", "buffered"),
                       ("httparse",) if name in ("response", "large") else requests)
    yield Case("http", "data-9", (), 8000000, (16 << 32) | (1 << 31) | 3, ("frame",), ("peek", "h2"))


def counters(stderr):
    events = [line.split(",") for line in stderr.splitlines() if ",instructions:u," in line]
    rss = re.findall(r"^rss-kib=(\d+)$", stderr, re.M)
    if (len(events) != 1 or len(events[0]) < 5 or events[0][2] != "instructions:u"
            or events[0][4] != "100.00" or not events[0][0].isdigit() or int(events[0][0]) == 0
            or len(rss) != 1 or int(rss[0]) == 0):
        raise ValueError(f"Missing, duplicate or multiplexed counters: {stderr}")
    return int(events[0][0]), int(rss[0])


def observe(case, image, engine, perf, smoke):
    n = min(case.iterations, 1000 if case.suite == "http" else 2) if smoke else case.iterations
    command = case.command(str(image), engine, n)
    with tempfile.TemporaryDirectory() as folder:
        for pipe in ("ctl", "ack"):
            os.mkfifo(Path(folder) / pipe)
        # GNU time must be inside perf, so that RSS excludes perf itself.
        args = [perf, "stat", "-x,", "-e", "instructions:u", "-D", "-1",
                f"--control=fifo:{folder}/ctl,{folder}/ack", "--",
                "/usr/bin/time", "-f", "rss-kib=%M", *command]
        run = subprocess.run(args, cwd=HTTP if case.suite == "http" else ROOT, timeout=180,
                             env=dict(os.environ, LC_ALL="C", TD_PERF_DIR=folder),
                             capture_output=True, text=True)
    if run.returncode:
        raise RuntimeError(f"{command} failed: {run.stdout}\n{run.stderr}")
    record = json.loads(run.stdout)
    case.validate(record, engine, n)
    instructions, rss = counters(run.stderr)
    return dict(record, command=command, instructions=instructions, peak_rss_kib=rss,
                ns_per_item=record["elapsed_ns"] / record["count"],
                instructions_per_item=instructions / record["count"], stderr=run.stderr)


def summarize(case, rounds):
    """Use each rival's own paired ratios. Never splice together different TD variants."""
    result = {}
    for td in case.candidates:
        comparisons = {}
        for rival in case.rivals:
            metrics = {}
            for key in METRICS:
                a = [r[td][key] for r in rounds]
                b = [r[rival][key] for r in rounds]
                ratios = [x / y for x, y in zip(a, b)]
                metrics[key] = dict(td=statistics.median(a), rival=statistics.median(b),
                                    td_over_rival=statistics.median(ratios),
                                    paired_range=[min(ratios), max(ratios)])
            comparisons[rival] = metrics
        result[td] = comparisons
    return result


def scoreboard(summary, stream):
    """For each candidate and metric, show the hardest rival by paired median."""
    writer = csv.writer(stream, delimiter="\t", lineterminator="\n")
    writer.writerow(["group", "candidate", "metric", "rival", "td_over_rival", "min", "max"])
    for group, comparisons in summary.items():
        for td, rivals in comparisons.items():
            for key in METRICS:
                rival = max(rivals, key=lambda name: rivals[name][key]["td_over_rival"])
                metric = rivals[rival][key]
                writer.writerow([group, td, key, rival, metric["td_over_rival"], *metric["paired_range"]])


def winners(summary, stream):
    """A win requires one implementation to beat every rival on every metric."""
    writer = csv.writer(stream, delimiter="\t", lineterminator="\n")
    writer.writerow(["group", "all_pairs", "paired_medians"])
    for group, candidates in summary.items():
        strict, medians = [], []
        for engine, rivals in candidates.items():
            if not rivals:
                raise ValueError(f"Missing rivals for {group} / {engine}")
            metrics = [stats[key] for stats in rivals.values() for key in METRICS]
            if all(m["td_over_rival"] < 1 for m in metrics):
                medians.append(engine)
                if all(m["paired_range"][1] < 1 for m in metrics):
                    strict.append(engine)
        writer.writerow([group, ",".join(strict) or "-", ",".join(medians) or "-"])


def digest(path):
    with path.open("rb") as stream:
        sha = hashlib.sha256()
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            sha.update(block)
        return sha.hexdigest()


def select_cases(cases, suite=None, names=None, protobuf_confirmation=False):
    if names and suite:
        raise ValueError("Choose --case or --suite")
    if protobuf_confirmation and not names and not suite:
        suite = "protobuf"
    selected = [c for c in cases if (not suite or c.suite == suite) and (not names or c.name in names)]
    if not protobuf_confirmation:
        return selected

    # Keep the ARM64 confirmation's reader choices fixed across architectures.
    readers = {"full-plan-open": "generated-static", "full-decode": "generated-static",
               "large-decode": "slab"}
    result = []
    for case in selected:
        if case.suite != "protobuf":
            raise ValueError("--protobuf-confirmation requires protobuf cases")
        reader = readers.get(case.name, "generated-host")
        if reader not in case.candidates:
            raise ValueError(f"Missing confirmation reader {reader} for {case.name}")
        result.append(replace(case, candidates=(reader,)))
    return result


def main():
    cases = list(matrix())
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--revision", required=True, help="source revision including any overlay label")
    parser.add_argument("--images", type=Path, default=ROOT / "bazel-bin/benchmarks/comparison")
    parser.add_argument("--perf", default="perf")
    parser.add_argument("--cpu", type=int, required=True)
    parser.add_argument("--suite", choices=("json", "protobuf", "http"))
    parser.add_argument("--case", choices=[c.name for c in cases], action="append")
    parser.add_argument("--protobuf-confirmation", action="store_true",
                        help="run the preselected ARM64 protobuf readers against all original controls")
    parser.add_argument("--forks", type=int, default=8)
    parser.add_argument("--smoke", action="store_true", help="one short pass, no scores")
    args = parser.parse_args()
    if platform.system() != "Linux" or args.cpu not in os.sched_getaffinity(0):
        parser.error("Choose an available Linux CPU")
    if args.forks < 4 or args.forks % 2:
        parser.error("Use an even number of forks, at least four")
    try:
        cases = select_cases(cases, args.suite, args.case, args.protobuf_confirmation)
    except ValueError as error:
        parser.error(str(error))
    images = {"json": args.images / "json-comparison-v3",
              "protobuf": args.images / "truffledata-consumer", "http": HTTP / "static-only"}
    images = {c.suite: images[c.suite].resolve() for c in cases}
    os.sched_setaffinity(0, {args.cpu})
    cpu = Path(f"/sys/devices/system/cpu/cpu{args.cpu}")
    governor = cpu / "cpufreq/scaling_governor"
    files = [*images.values(), Path(__file__).resolve()]
    if "http" in images:
        # Regenerate inputs from the same locked build and check spans before any timing.
        check = HTTP / "target/release/head-probe"
        subprocess.run([check, "--prepare"], cwd=HTTP, check=True)
        files += [check, *sorted((HTTP / "inputs").iterdir())]
    if "json" in images:
        subprocess.run([images["json"], "--available", "simdjson-java"], check=True)
    hashes = {str(p): digest(p) for p in files}
    forks = 1 if args.smoke else args.forks
    host = dict(revision=args.revision, sha256=hashes, cpu=args.cpu, kernel=platform.release(),
                hostname=platform.node(), cpuinfo=next(block for block in Path("/proc/cpuinfo").read_text().split("\n\n")
                            if block and block.splitlines()[0].split()[-1] == str(args.cpu)),
                siblings=(cpu / "topology/thread_siblings_list").read_text().strip(),
                governor=governor.read_text().strip() if governor.exists() else None,
                perf=subprocess.check_output([args.perf, "--version"], text=True).strip(),
                forks=forks, smoke=args.smoke, cases=[asdict(c) for c in cases],
                started=time.time(), load=os.getloadavg())
    run_cases(args.output, cases, host, files,
              lambda case, engine: observe(case, images[case.suite], engine, args.perf, args.smoke))


def run_cases(out, cases, host, files, sample_for):
    """Run a paired capture. Callers select the host-specific measurement backend."""
    hashes = host["sha256"]
    forks = host["forks"]
    out.mkdir(parents=True, exist_ok=False)
    (out / "manifest.json").write_text(json.dumps(host, indent=2) + "\n")
    summary = {}
    with (out / "samples.jsonl").open("x") as raw:
        for case in cases:
            rounds = []
            print(case.suite, case.name, flush=True)
            for fork in range(forks):
                row = {}
                for engine in case.order(fork):
                    sample = sample_for(case, engine)
                    row[engine] = sample
                    raw.write(json.dumps(dict(suite=case.suite, group=case.name, fork=fork,
                                              load=os.getloadavg(), **sample)) + "\n")
                    raw.flush()
                rounds.append(row)
            if not host["smoke"]:
                summary[case.name] = summarize(case, rounds)
    if hashes != {str(p): digest(p) for p in files}:
        raise ValueError("Image, harness or input changed during measurement")
    if not host["smoke"]:
        (out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
        with (out / "scoreboard.tsv").open("x") as stream:
            scoreboard(summary, stream)
        with (out / "winners.tsv").open("x") as stream:
            winners(summary, stream)
    (out / "complete.json").write_text(json.dumps(dict(finished=time.time(), load=os.getloadavg())) + "\n")


if __name__ == "__main__":
    main()
