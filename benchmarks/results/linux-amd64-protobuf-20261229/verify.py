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


def check_replicas():
    reference = json.loads(read(HERE / "text/manifest.json"))
    profile = json.loads(read(HERE / "text/profiles.json.gz"))
    paths = set()
    records = []
    for name in ("text", "ram1", "ram2"):
        directory = HERE / name
        manifest = json.loads(read(directory / "manifest.json"))
        raw = read(directory / "samples.jsonl.gz").splitlines()
        records.extend([[name, *map(str, row)] for row in margins(manifest, map(json.loads, raw))])
        if name == "text":
            continue
        for key in ("hostname", "kernel", "cpu", "governor", "revision", "forks", "cases"):
            assert manifest[key] == reference[key]
        assert (directory / "fs").read_text().strip() == "tmpfs"
        hashes = {path: sha for sha, path in
                  (line.split() for line in (directory / "score.sha256").read_text().splitlines())}
        assert hashes["images/truffledata-consumer"] == score_hash(manifest) == score_hash(reference)
        assert hashes["images/consumer-fixed-profile"] == next(iter(profile["binary_sha256"].values()))
        for driver in ("fixed_work.py", "fixed_profile.py"):
            assert hashes["tools/bench/" + driver] == digest(ROOT / "tools/bench" / driver)
        data = json.loads(read(directory / "profiles.json.gz"))
        binary, = data["binary_sha256"]
        assert data["binary_sha256"][binary] == hashes["images/consumer-fixed-profile"]
        parent = Path(binary).parent
        assert parent.parent == Path("/dev/shm")
        assert str(parent / "truffledata-consumer") in manifest["sha256"]
        paths.add(parent)
    assert len(paths) == 2
    with (HERE / "rss/margins.tsv").open() as stream:
        assert list(csv.reader(stream, delimiter="\t"))[1:] == records
    print("Independent image copies and RSS margins verified")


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


def check(directory):
    manifest = json.loads(read(directory / "manifest.json"))
    assert not manifest["smoke"] and manifest["forks"] == 8
    assert (directory / "complete.json").is_file()
    expected = ROOT / "benchmarks/results/arm64-protobuf-close-20261229/steady/manifest.json"
    cases = json.loads(read(expected))["cases"]
    paired = "baseline" in manifest
    if paired:
        assert len(manifest["cases"]) == 10
        cases = [c for c in cases if c["name"] in {r["name"] for r in manifest["cases"]}]
        for case in cases:
            case["rivals"] = [case["candidates"][0] + "-before"]
        before, after = ("base", "tag") if directory.name == "pair" else ("tag", "text")
        baseline = json.loads(read(HERE / before / "manifest.json"))
        confirmation = json.loads(read(HERE / after / "manifest.json"))
        assert manifest["baseline"] == baseline["revision"]
        trial = HERE / "text-pair" if directory.name == "mapped" else directory
        assert hashlib.sha256(read(trial / "source.patch.gz")).hexdigest() == manifest["revision"].split("+")[1]
    assert manifest["cases"] == cases
    hashes = manifest["sha256"]
    for name, sha in hashes.items():
        if name.endswith(("/pair.py", "/text-pair.py", "/mapped.py")):
            assert digest(HERE / Path(name).name) == sha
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
                    assert hashes[image] == score_hash(baseline if engine != reader else confirmation)
                else:
                    assert hashes[image] == score_hash(manifest)
                assert counters(row["stderr"]) == (row["instructions"], row["peak_rss_kib"])
                assert row["ns_per_item"] == row["elapsed_ns"] / row["count"]
                assert row["instructions_per_item"] == row["instructions"] / row["count"]
                cells.add((case.name, engine))
                scores[engine] = row
            rounds.append(scores)
        summary[case.name] = summarize(case, rounds)
    assert next(rows, None) is None and len(cells) == (20 if paired else 40)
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
    assert allocations["harness_sha256"] == digest(HERE / "allocation.py")
    assert rss["binary_sha256"] == {k: v for k, v in manifest["sha256"].items() if not k.endswith(".py")}
    assert [allocations["binary_sha256"]] == list(rss["binary_sha256"].values())
    images = ROOT / "images" / ("text" if directory.name in ("ram1", "ram2") else directory.name)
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
    for name in ("base", "pair", "tag", "text-pair", "mapped", "text", "ram1", "ram2"):
        check(HERE / name)
    check_mappings()
    check_replicas()
    check_diagnostics()
