"""Check the Linux amd64 protobuf scores and the optional unpacked profile archive."""
import gzip
import hashlib
import io
import json
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
sys.path.insert(0, str(ROOT / "tools/bench"))
from fixed_work import Case, counters, digest, scoreboard, summarize, winners


def read(path):
    data = path.read_bytes()
    return gzip.decompress(data) if path.suffix == ".gz" else data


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
        before, after = {"pair": ("base", "tag"), "text-pair": ("tag", "text")}[directory.name]
        baseline = json.loads(read(HERE / before / "manifest.json"))
        confirmation = HERE / after / "manifest.json"
        assert manifest["baseline"] == baseline["revision"]
        assert hashlib.sha256(read(directory / "source.patch.gz")).hexdigest() == manifest["revision"].split("+")[1]
    assert manifest["cases"] == cases
    hashes = manifest["sha256"]
    for name, sha in hashes.items():
        if name.endswith(("/pair.py", "/text-pair.py")):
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
                if engine != reader:
                    assert hashes[image] == baseline["sha256"][image]
                elif paired and confirmation.exists():
                    assert hashes[image] == json.loads(read(confirmation))["sha256"][image]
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
    images = ROOT / "images" / directory.name
    if images.exists():
        for binary, sha in (rss["binary_sha256"] | data["binary_sha256"]).items():
            assert digest(images / Path(binary).name) == sha
    cases = {c["name"]: Case(**c) for c in manifest["cases"]}
    files = ROOT / "profiles" / directory.name
    samples = 0
    for group, engine in cells:
        item = data["results"][group][engine]
        case = cases[group]
        memory = rss["results"][group][engine]
        assert memory["command"] == case.command(next(iter(rss["binary_sha256"])), engine, case.iterations)
        assert memory["memory_kib"] == item["memory_kib"]
        if group != "full-plan-open":
            report = allocations["results"][group][engine]
            assert (report["engine"], report["runtime"], report["checksum"]) == (engine, "svm", case.checksum)
            assert len(report["java_bytes_per_row"]) == 3
        assert item["command"][0] in data["binary_sha256"]
        assert item["samples"] >= 100 and 0 <= item["unknown_leaves"] <= .05 * item["samples"]
        if group.endswith(("-resident", "-heap", "-peak")):
            assert item["guest_frames"] > 0
        assert item["jfr_events"]["NativeMemoryUsagePeak"] > 0 and item["jfr_events"]["ExecutionSample"] > 0
        assert len(item["counters_per_item"]) == 2
        for counts in item["counters_per_item"]:
            assert counts["cycles"] > 0 and counts["instructions"] > 0
        assert all(v["VmHWM"] >= v["VmRSS"] > 0 for v in item["memory_kib"].values())
        if files.exists():
            for name, sha in item["artifacts"].items():
                assert digest(files / group / engine / name) == sha, (group, engine, name)
        samples += item["samples"]
    print(directory.name, len(cells), "profiles verified,", samples, "samples")


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Run with assertions enabled")
    for name in ("base", "pair", "tag"):
        check(HERE / name)
