"""Build and compare the runtime-shaped cases against local publication jars."""

import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import statistics
import subprocess
import urllib.request

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "build/adapter-bench"
BIN = ROOT / "bazel-bin"
RELEASE = BIN / "tools/release"
BASE = "core tape json json-bindings yaml jackson kotlinx snakeyaml".split()
JVM = ["yaml-java", "yaml-snakeyaml"]
SVM = ["yaml-native", "yaml-bindings"]
MAIN = "bench.RuntimeBenchKt"
PINS = {
    "org.jetbrains.kotlin:kotlin-serialization-compiler-plugin:2.5.0": "41b6874c7824ab4032895085f73737ba49b604b6a56f126d60212d58a6b7ae2c",
    "org.jetbrains.kotlin:kotlin-stdlib:2.5.0": "6163cdd7e635d01bf9f0329f9b4e7f67bb46454497c235e82d129fee470183a7",
    "org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.13.0": "db2eb98f585a408970ce726af9dfbaccbdfe5df498ccd9dba9918d208974302d",
    "org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.13.0": "389b0dd9b4b952db889c160a2478b1cbe54680804f5315756108389dbe9df251",
}


def peer(coordinate, digest):
    group, name, version = coordinate.split(":")
    relative = f"{group.replace('.', '/')}/{name}/{version}/{name}-{version}.jar"
    path = Path.home() / ".m2/repository" / relative
    if not path.exists():
        path = OUT / Path(relative).name
        if not path.exists():
            urllib.request.urlretrieve(
                "https://repo.maven.apache.org/maven2/" + relative, path
            )
    if hashlib.sha256(path.read_bytes()).hexdigest() != digest:
        raise ValueError(f"Unexpected checksum for {coordinate}")
    return path


def single(paths):
    (path,) = paths
    return path


def artifact(module):
    return single(
        p
        for p in (RELEASE / module).glob("dev/elide/*/*/*.jar")
        if not p.name.endswith(("-sources.jar", "-javadoc.jar"))
    )


def summarize(path):
    groups = {}
    with path.open() as f:
        for row in csv.DictReader(f):
            key = (row["runtime"], row["case"], int(row["bytes"]))
            sample = (int(row["fork"]), int(row["round"]))
            pairs = groups.setdefault(key, {})
            if (
                sample in pairs
                or row["stock_first"] != str(sum(sample) % 2 == 0).lower()
            ):
                raise ValueError(f"Unexpected sample for {key} {sample}")
            pairs[sample] = (float(row["stock_ns"]), float(row["adapter_ns"]))
    expected = {(fork, r) for fork in range(3) for r in range(8)}
    if len(groups) != 17 or any(set(pairs) != expected for pairs in groups.values()):
        raise ValueError(
            "Incomplete run, expected nine native and eight JVM cases with 24 pairs each"
        )
    print(
        "| Runtime | Case | Bytes | Stock ns | Adapter ns | Paired ratio | Fork range |"
    )
    print("| --- | --- | ---: | ---: | ---: | ---: | ---: |")
    for (engine, name, size), pairs in groups.items():
        stock, adapter = zip(*pairs.values())
        ratios = {k: b / a for k, (a, b) in pairs.items()}
        forks = [statistics.median(ratios[f, r] for r in range(8)) for f in range(3)]
        print(
            f"| {engine} | {name} | {size} | {statistics.median(stock):,.0f} | "
            f"{statistics.median(adapter):,.0f} | {statistics.median(ratios.values()):.2f} | "
            f"{min(forks):.2f}–{max(forks):.2f} |"
        )


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--built", action="store_true", help="reuse local Bazel publication outputs"
    )
    parser.add_argument("--smoke", action="store_true")
    parser.add_argument("--summary", type=Path)
    args = parser.parse_args()
    if args.summary:
        summarize(args.summary)
        return

    os.chdir(ROOT)
    OUT.mkdir(parents=True, exist_ok=True)
    if not args.built:
        subprocess.run(
            [
                "bazelisk",
                "build",
                "--config=local",
                *[f"//tools/release:{m}_binary" for m in BASE + JVM + SVM],
                "//tools/release:json_archive",
                "//tools/release:yaml_archive",
            ],
            check=True,
        )
    plugin, *peers = [peer(k, v) for k, v in PINS.items()]
    for coord, digest, *_ in json.loads(Path("maven_install.json").read_text())[
        "artifacts"
    ]:
        if coord.split(":")[1] in (
            "jackson-annotations",
            "jackson-core",
            "jackson-databind",
            "snakeyaml-engine",
        ):
            peers.append(peer(coord, digest))
    sdk = BIN / "external/rules_jvm_external++maven+maven/org/graalvm/sdk"
    peers += [
        single((sdk / module).glob(f"*/{module}-*.jar"))
        for module in ("word", "nativeimage")
    ]
    classes = OUT / "cases.jar"
    base = [artifact(m) for m in BASE] + peers

    def cp(paths):
        return os.pathsep.join(map(str, paths))

    subprocess.run(
        [
            "kotlinc",
            "-no-stdlib",
            f"-Xplugin={plugin}",
            "-cp",
            cp(base),
            "benchmarks/adapters/RuntimeBench.kt",
            "adapters/tests/Generated.kt",
            "-d",
            classes,
        ],
        check=True,
    )
    java = ["java", "-cp", cp([classes] + base + [artifact(m) for m in JVM])]
    subprocess.run(java + ["GeneratedKt"], check=True)
    image = OUT / "runtime-bench"
    mac = os.uname().sysname == "Darwin"
    subprocess.run(
        [
            "native-image",
            "-O2",
            "--parallelism=8",
            "-march=compatibility",
            "--features=dev.elide.truffledata.json.JsonInputFeature",
            "-H:+UnlockExperimentalVMOptions",
            *([f"-H:CCompilerPath={ROOT}/adapters/macos-cc.sh"] if mac else []),
            *[
                f"-H:NativeLinkerOption={RELEASE}/lib{m}_archive.a"
                for m in ("json", "yaml")
            ],
            "-H:NativeLinkerOption=" + ("-lc++" if mac else "-lstdc++"),
            "-H:-UnlockExperimentalVMOptions",
            "-cp",
            cp([classes] + base + [artifact(m) for m in SVM]),
            MAIN,
            "-o",
            image,
        ],
        check=True,
    )
    engines = [([image], "svm"), (java + [MAIN], "jvm")]
    for cmd, engine in engines:
        subprocess.run(cmd + [engine, "0", "smoke"], check=True)
    if args.smoke:
        return
    path = OUT / "samples.csv"
    with path.open("w") as output:
        print(
            "runtime,fork,case,bytes,round,stock_first,stock_ns,adapter_ns",
            file=output,
            flush=True,
        )
        for fork in range(3):
            for cmd, engine in engines if fork % 2 == 0 else reversed(engines):
                print(f"{engine} fork {fork}", flush=True)
                subprocess.run(cmd + [engine, str(fork)], stdout=output, check=True)
    summarize(path)


if __name__ == "__main__":
    main()
