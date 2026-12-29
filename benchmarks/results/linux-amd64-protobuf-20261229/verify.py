"""Check the Linux amd64 protobuf scores and the optional unpacked profile archive."""
import csv
import gzip
import hashlib
import io
import json
from pathlib import Path
import statistics
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
sys.path.insert(0, str(ROOT / "tools/bench"))
from fixed_work import Case, counters, digest, scoreboard, summarize, winners
from protobuf_rss import margins


def read(path):
    data = path.read_bytes()
    return gzip.decompress(data) if path.suffix == ".gz" else data


def score_hash(manifest):
    sha, = [v for k, v in manifest["sha256"].items() if k.endswith("/truffledata-consumer")]
    return sha


def check_replicas(origin, copies, report, deployments=()):
    reference = json.loads(read(HERE / origin / "manifest.json"))
    profile = json.loads(read(HERE / origin / "profiles.json.gz"))
    expected = {
        "truffledata-consumer": score_hash(reference),
        "consumer-fixed-profile": next(iter(profile["binary_sha256"].values())),
    }
    paths = set()
    records = []
    replicas = []
    for name in (origin, *deployments, *copies):
        directory = HERE / name
        manifest = json.loads(read(directory / "manifest.json"))
        raw = read(directory / "samples.jsonl.gz").splitlines()
        rows = list(margins(manifest, map(json.loads, raw)))
        records.extend([[name, *map(str, row)] for row in rows])
        print(name, sum(row[7] for row in rows), "RSS wins, median range",
              statistics.median(row[4] - row[2] for row in rows), "KiB, smallest lead",
              min(row[5] for row in rows), "KiB")
        for key in ("hostname", "kernel", "cpu", "governor", "revision", "forks", "cases"):
            assert manifest[key] == reference[key]
        data = json.loads(read(directory / "profiles.json.gz"))
        binary, = data["binary_sha256"]
        assert data["binary_sha256"][binary] == expected["consumer-fixed-profile"]
        parent = Path(binary).parent
        assert manifest["sha256"][str(parent / "truffledata-consumer")] == expected["truffledata-consumer"]
        if name not in copies:
            assert parent.parent != Path("/dev/shm")
            if origin == "disk":
                assert (directory / "fs").read_text().strip() == "ext2/ext3"
                assert (directory / "score.sha256").read_text().splitlines() == [
                    expected["truffledata-consumer"] + "  images/truffledata-consumer",
                    digest(ROOT / "tools/bench/fixed_work.py") + "  tools/bench/fixed_work.py",
                ]
                assert parent.parent.name == name
            continue
        replicas.append(rows)
        assert parent.parent == Path("/dev/shm")
        if origin == "text":
            assert (directory / "fs").read_text().strip() == "tmpfs"
            hashes = {path: sha for sha, path in
                      (line.split() for line in (directory / "score.sha256").read_text().splitlines())}
            for image, sha in expected.items():
                assert hashes["images/" + image] == sha
            for driver in ("fixed_work.py", "fixed_profile.py"):
                assert hashes["tools/bench/" + driver] == digest(ROOT / "tools/bench" / driver)
        else:
            assert json.loads(read(directory / "staging.json")) == {
                "filesystem": "tmpfs", "images": str(parent), "sha256": expected}
        paths.add(parent)
    assert len(paths) == len(copies)
    with (HERE / "rss" / report).open() as stream:
        assert list(csv.reader(stream, delimiter="\t"))[1:] == records
    differences = [abs(a[3] - b[3]) for a, b in zip(*replicas, strict=True)]
    print(origin, "independent copies and RSS margins verified, absolute shifts in reader medians",
          statistics.median(differences), "KiB typical,", max(differences), "KiB maximum")


FOCUSED = {"ascii": "rebase"}


def diagnostic_hash(directory):
    value, = json.loads(read(directory / "profiles.json.gz"))["binary_sha256"].values()
    return value


def check_rebase(captures):
    reference = json.loads(read(HERE / "transfer/manifest.json"))
    records = []
    for name in ("transfer", *captures):
        directory = HERE / name
        manifest = json.loads(read(directory / "manifest.json"))
        for key in ("hostname", "kernel", "cpu", "governor"):
            assert manifest[key] == reference[key]
        if name in FOCUSED:
            full = json.loads(read(HERE / FOCUSED[name] / "manifest.json"))
            assert manifest["revision"] == full["revision"]
            assert score_hash(manifest) == score_hash(full)
            assert diagnostic_hash(directory) == diagnostic_hash(HERE / FOCUSED[name])
        else:
            assert manifest["cases"] == reference["cases"] and manifest["forks"] == reference["forks"]
        assert (directory / "fs").read_text().strip() == "ext2/ext3"
        assert (directory / "score.sha256").read_text().splitlines() == [
            score_hash(manifest) + "  images/truffledata-consumer",
            digest(ROOT / "tools/bench/fixed_work.py") + "  tools/bench/fixed_work.py",
        ]
        raw = read(directory / "samples.jsonl.gz").splitlines()
        rows = list(margins(manifest, map(json.loads, raw)))
        records.extend([[name, *map(str, row)] for row in rows])
        print(name, sum(row[7] for row in rows), "RSS wins, smallest lead", min(row[5] for row in rows), "KiB")
    with (HERE / "rebased/margins.tsv").open() as stream:
        assert list(csv.reader(stream, delimiter="\t"))[1:] == records
    with (HERE / "rebased/commits.tsv").open() as stream:
        commits = list(csv.DictReader(stream, delimiter="\t"))
    assert len({c["original"] for c in commits}) == len({c["rebased"] for c in commits}) == len(commits)
    assert commits[-1]["rebased"] == json.loads(read(HERE / "rebase/manifest.json"))["revision"]


def check_trial_allocations(directory, cases):
    allocations = json.loads(read(directory / "allocations.json.gz"))
    assert allocations.keys() == {meta["name"] for meta in cases}
    for meta in cases:
        case = Case(**meta)
        group = allocations[case.name]
        assert list(group) == list(case.order(0))
        for label, item in group.items():
            assert item["engine"] == label.removesuffix("-before")
            assert (item["mode"], item["stage"]) == tuple(case.args)
            assert (item["runtime"], item["rows"], item["checksum"]) == ("svm", 32, case.checksum)
            assert len(item["java_bytes_per_row"]) == 3 and min(item["java_bytes_per_row"]) >= 0


def check_diagnostics():
    baseline = json.loads(read(HERE / "text/manifest.json"))
    cases = {c["name"]: Case(**c) for c in baseline["cases"]}
    options = {"disk": [], "tmpfs": [], "young": ["-Xmn16m"],
               "proportionate": ["-XX:InitialCollectionPolicy=Proportionate"]}
    for name, labels, groups, forks in [
        ("probe", ("original", "staged", "reloaded"),
         ("full-peak", "full-resident", "text-ascii-256-resident", "sparse-heap"), 8),
        ("screen", options, ("full-peak", "full-resident", "text-ascii-256-resident", "sparse-heap",
                            "full-decode", "holdout-sparse-resident", "large-resident"), 4),
    ]:
        expected = {(g, f, label, e) for g in groups for f in range(forks)
                    for label in labels for e in (*cases[g].candidates, "stock")}
        raw = read(HERE / "rss" / (name + ".jsonl.gz")).splitlines()
        for row in map(json.loads, raw):
            case = cases[row["group"]]
            engine = row.get("engine", row.get("reader"))
            expected.remove((case.name, row["fork"], row["label"], engine))
            assert row["sha256"] == score_hash(baseline)
            cmd = case.command(row["command"][0], engine, case.iterations)
            if name == "screen":
                cmd[2:2] = options[row["label"]]
                case.validate(row, engine, case.iterations)
                assert counters(row["stderr"]) == (row["instructions"], row["peak_rss_kib"])
            else:
                assert set(row["memory_kib"]) == {"after_warmup", "after_loop"}
                for status in row["memory_kib"].values():
                    assert status["VmRSS"] == sum(status[k] for k in ("RssAnon", "RssFile", "RssShmem"))
                    assert status["maps_kib"]["image-r-xp"]["Rss"] > 0
            assert cmd == row["command"]
        assert not expected
        print(name, len(raw), "diagnostic processes verified")


def check_mappings():
    labels = ("tag", "tag-copy", "text", "text-copy")
    hashes = {name: score_hash(json.loads(read(HERE / name / "manifest.json"))) for name in ("tag", "text")}
    probes = list(map(json.loads, read(HERE / "mapped/mapping.jsonl.gz").splitlines()))
    cases = json.loads(read(HERE / "text/manifest.json"))["cases"]
    groups = ("full-resident", "text-ascii-4096-resident", "text-utf8-256-resident")
    assert len(probes) == len(groups) * 4 * len(labels)
    seen = set()
    for probe in probes:
        group, label, index = probe["group"], probe["image"], probe["round"]
        assert group in groups and label in labels and index in range(4)
        assert probe["sha256"] == hashes[label.removesuffix("-copy")]
        case = Case(**next(c for c in cases if c["name"] == group))
        image = probe["command"][0]
        assert probe["command"] == case.command(image, case.candidates[0], case.iterations)
        assert set(probe["memory_kib"]) == {"after_warmup", "after_loop"}
        for snapshot in probe["memory_kib"].values():
            assert snapshot["VmRSS"] == sum(snapshot[k] for k in ("RssAnon", "RssFile", "RssShmem"))
        seen.add((group, index, label))
    assert len(seen) == len(probes)
    print(len(probes), "file mapping probes verified")


# The paired comparisons with allocation probes use the same twelve-reader design.
# None denotes a rejected trial whose score image is identified by its build digest.
TRIALS = {
    "compact-pair": ("ram1", "compact1"),
    "single-pair": ("rebase", None),
    "short-pair": ("rebase", None),
}


def check(directory):
    manifest = json.loads(read(directory / "manifest.json"))
    focused = directory.name in FOCUSED
    assert not manifest["smoke"] and manifest["forks"] == (16 if focused else 8)
    assert (directory / "complete.json").is_file()
    expected = ROOT / "benchmarks/results/arm64-protobuf-close-20261229/steady/manifest.json"
    cases = json.loads(read(expected))["cases"]
    if focused:
        cases = [c for c in cases if c["name"] == "text-ascii-16-resident"]
    paired = "baseline" in manifest
    if paired:
        assert len(manifest["cases"]) == (12 if directory.name in TRIALS else 10)
        cases = [c for c in cases if c["name"] in {r["name"] for r in manifest["cases"]}]
        for case in cases:
            case["rivals"] = [case["candidates"][0] + "-before"]
        if directory.name in TRIALS:
            before, after = TRIALS[directory.name]
            check_trial_allocations(directory, cases)
        else:
            before, after = ("base", "tag") if directory.name == "pair" else ("tag", "text")
        baseline = json.loads(read(HERE / before / "manifest.json"))
        if after is None:
            # Rejected trials have no confirmation run. Check the candidate against its build digest.
            candidate, filename = (directory / "score.sha256").read_text().split()
            assert filename == "images/truffledata-consumer"
            image = ROOT / "images" / directory.name.removesuffix("-pair") / Path(filename).name
            if image.exists():
                assert digest(image) == candidate
        else:
            candidate = score_hash(json.loads(read(HERE / after / "manifest.json")))
        assert manifest["baseline"] == baseline["revision"]
        trial = HERE / "text-pair" if directory.name == "mapped" else directory
        assert hashlib.sha256(read(trial / "source.patch.gz")).hexdigest() == manifest["revision"].split("+")[1]
    assert manifest["cases"] == cases
    hashes = manifest["sha256"]
    for name, sha in hashes.items():
        if name.endswith(("/pair.py", "/text-pair.py", "/mapped.py", "/repeats.py", "/pair-single.py")):
            assert digest(HERE / Path(name).name) == sha
        elif name.endswith("/pair-short.py"):
            assert hashlib.sha256(read(directory / "pair-short.py.gz")).hexdigest() == sha
        elif name.endswith(".py"):
            assert digest(ROOT / "tools/bench" / Path(name).name) == sha
    raw = read(directory / "samples.jsonl.gz")
    rows = iter(map(json.loads, raw.splitlines()))
    cells, summary = set(), {}
    for meta in manifest["cases"]:
        case = Case(**meta)
        rounds = []
        for fork in range(manifest["forks"]):
            scores = {}
            for engine in case.order(fork):
                row = next(rows)
                assert (row["suite"], row["group"], row["fork"]) == ("protobuf", case.name, fork)
                assert row["engine"] == engine
                reader = engine.removesuffix("-before")
                case.validate(dict(row, engine=reader), reader, case.iterations)
                image = row["command"][0]
                assert image in hashes and row["command"] == case.command(image, reader, case.iterations)
                if paired:
                    assert hashes[image] == (score_hash(baseline) if engine != reader else candidate)
                else:
                    assert hashes[image] == score_hash(manifest)
                assert counters(row["stderr"]) == (row["instructions"], row["peak_rss_kib"])
                assert row["ns_per_item"] == row["elapsed_ns"] / row["count"]
                assert row["instructions_per_item"] == row["instructions"] / row["count"]
                cells.add((case.name, engine))
                scores[engine] = row
            rounds.append(scores)
        summary[case.name] = summarize(case, rounds)
    assert next(rows, None) is None and len(cells) == (2 * len(cases) if paired or focused else 40)
    assert json.loads(read(directory / "summary.json.gz")) == summary
    for filename, writer in [("scoreboard.tsv", scoreboard), ("winners.tsv", winners)]:
        result = io.StringIO()
        writer(summary, result)
        assert result.getvalue() == (directory / filename).read_text()
    print(directory.name, len(raw.splitlines()), "scores verified")
    if not paired:
        check_profiles(directory, manifest, raw, cells)


def check_profiles(directory, manifest, raw, cells):
    data = json.loads(read(directory / "profiles.json.gz"))
    rss = json.loads(read(directory / "rss.json.gz"))
    allocations = json.loads(read(directory / "allocations.json.gz"))
    for probe in data, rss, allocations:
        assert probe["diagnostic_only"] is True
        assert probe["revision"] == manifest["revision"] and probe["cpu"] == manifest["cpu"]
        assert probe["scores_sha256"] == hashlib.sha256(raw).hexdigest()
        expected = cells if probe is not allocations else {c for c in cells if c[0] != "full-plan-open"}
        assert {(g, e) for g, group in probe["results"].items() for e in group} == expected
    assert data["harness_sha256"] == digest(ROOT / "tools/bench/fixed_profile.py")
    previous = directory / "fixed_profile.py.gz"
    driver = hashlib.sha256(read(previous)).hexdigest() if previous.exists() else data["harness_sha256"]
    assert rss["harness_sha256"] == driver
    replay = "rss/alloc-replay.py" if directory.name in ("compact1", "compact2") else "allocation.py"
    assert allocations["harness_sha256"] == digest(HERE / replay)
    assert rss["binary_sha256"] == {k: v for k, v in manifest["sha256"].items() if not k.endswith(".py")}
    assert [allocations["binary_sha256"]] == list(rss["binary_sha256"].values())
    aliases = {"ram1": "text", "ram2": "text", "compact1": "disk", "compact2": "disk", "transfer": "disk", **FOCUSED}
    images = ROOT / "images" / aliases.get(directory.name, directory.name)
    if images.exists():
        for binary, sha in (rss["binary_sha256"] | data["binary_sha256"]).items():
            assert digest(images / Path(binary).name) == sha
    cases = {c["name"]: Case(**c) for c in manifest["cases"]}
    with (HERE / "profile-coverage.tsv").open() as stream:
        rows = [r for r in csv.reader(stream, delimiter="\t") if r[0] == directory.name]
    coverage = {(r[1], r[2]): r[3:] for r in rows}
    assert len(rows) == len(cells) and coverage.keys() == cells
    files = ROOT / "profiles" / directory.name
    samples = 0
    for group, engine in cells:
        item = data["results"][group][engine]
        case = cases[group]
        memory = rss["results"][group][engine]
        assert memory["command"] == case.command(next(iter(rss["binary_sha256"])), engine, case.iterations)
        assert memory["memory_kib"] == item["memory_kib"]
        allocated = ""
        if group != "full-plan-open":
            report = allocations["results"][group][engine]
            assert (report["engine"], report["runtime"], report["checksum"]) == (engine, "svm", case.checksum)
            assert len(report["java_bytes_per_row"]) == 3
            allocated = statistics.median(report["java_bytes_per_row"])
        assert item["command"][0] in data["binary_sha256"]
        assert item["samples"] >= 100 and 0 <= item["unknown_leaves"] <= .05 * item["samples"]
        if group.endswith(("-resident", "-heap", "-peak")):
            assert item["guest_frames"] > 0
        assert item["jfr_events"]["NativeMemoryUsagePeak"] > 0 and item["jfr_events"]["ExecutionSample"] > 0
        assert len(item["counters_per_item"]) == 2
        for counts in item["counters_per_item"]:
            assert counts["cycles"] > 0 and counts["instructions"] > 0
        assert all(v["VmHWM"] >= v["VmRSS"] > 0 for v in item["memory_kib"].values())
        assert coverage[group, engine] == list(map(str, (
            item["samples"], item["unknown_leaves"], item["kernel_samples"], item["guest_frames"],
            item["jfr_events"]["ExecutionSample"], item["jfr_events"]["NativeMemoryUsagePeak"],
            allocated, item["memory_kib"]["after_warmup"]["VmHWM"], item["memory_kib"]["after_loop"]["VmHWM"],
        )))
        if files.exists():
            for name, sha in item["artifacts"].items():
                assert digest(files / group / engine / name) == sha, (group, engine, name)
        samples += item["samples"]
    print(directory.name, len(cells), "profiles verified,", samples, "samples")


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Run with assertions enabled")
    for name in ("base", "pair", "tag", "text-pair", "mapped", "text", "ram1", "ram2",
                 "compact-pair", "compact1", "compact2", "disk", "transfer", "rebase",
                 "ascii", "single-pair", "short-pair"):
        check(HERE / name)
    check_mappings()
    check_replicas("text", ("ram1", "ram2"), "margins.tsv")
    check_replicas("disk", ("compact1", "compact2"), "compact.tsv", deployments=("transfer",))
    check_rebase(("rebase", "ascii"))
    check_diagnostics()
