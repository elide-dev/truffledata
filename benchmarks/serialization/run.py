"""Measure fresh Java object streams and V8 values with local publication jars."""

import argparse
import csv
import hashlib
import os
from pathlib import Path
import shutil
from statistics import median
import subprocess
import urllib.request

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
OUT = ROOT / "build/serialization-bench"
MODULES = ("core", "jvm", "v8")
PLANS = ("jvm", "v8", "jvm_contract", "v8_contract")
PEERS = {
    "org.apache.fory:fory-core:1.7.8": "eedd729521b47da25b33215678959a59d998f1cce21345cd6c0ed9bff7854922",
    "com.esotericsoftware:kryo:5.7.1": "a2190ef7d99c6d54e1e9c5a5c506112bafc22135ba2c9577e605b877ae64b9fd",
    "com.esotericsoftware:minlog:1.3.1": "5d4d632cfbebfe0a7644501cc303570b691406181bee65e9916b921c767d7c72",
    "com.esotericsoftware:reflectasm:1.11.9": "712b44da79a5b7f47a28cbfcb3d8ecfc872fae349c48aa4d3e38a5d69956afce",
    "org.objenesis:objenesis:3.6": "6ecc0fc776af04e2bfd2bf42d618ab5161440dcb8a0e7dff9e84c065c7cec3dd",
    "io.smallrye.classfile:jdk-classfile-backport:27": "9d9524307e847200dbfd556ea85b928d8c5bbbcae312908ac22ea6866b47e792",
    "io.smallrye.common:smallrye-common-constraint:2.20.0": "4469ff38d29e5c93b0af1f0e17d794c0ea91382aabaf796fc0e251f3a0bab3a3",
    "io.smallrye.serial:smallrye-serial:1": "78ff810a9c4875a437cc2d9f952aeb2f55cd86acc5f4218cdc54c4d91defcdbb",
}
MAIN = "bench.SerializationBench"
HEADER = "runtime,format,case,op,engine,bytes,fork,round,position,count,elapsed_ns,ns_per_op,allocated_bytes_per_op"
SHAPES = ("text", "bytes", "record", "cycle")
JAVA_SHAPES = ("text", "unicode", "bytes", "record", "cycle", "batch")
JAVA_ENGINES = ("td", "smallrye", "jdk", "kryo", "fory")
PROBE_FILE = "kryo-probe.csv"


def peer(coordinate, digest):
    group, name, version = coordinate.split(":")
    rel = f"{group.replace('.', '/')}/{name}/{version}/{name}-{version}.jar"
    jar = Path.home() / ".m2/repository" / rel
    if not jar.is_file():
        jar = OUT / Path(rel).name
        if not jar.is_file():
            urllib.request.urlretrieve(
                "https://repo.maven.apache.org/maven2/" + rel, jar
            )
    if hashlib.sha256(jar.read_bytes()).hexdigest() != digest:
        raise ValueError(f"Unexpected checksum for {coordinate}")
    return jar


def artifacts(version, jvm_jar, bazel_bin):
    base = bazel_bin / "tools/release"
    dirs = [base / m / f"dev/elide/truffledata-{m}" for m in MODULES]
    if not version:
        versions = set.intersection(
            *({d.name for d in p.iterdir() if d.is_dir()} for p in dirs)
        )
        if len(versions) != 1:
            raise ValueError(f"Select a common local --version from {sorted(versions)}")
        version = versions.pop()
    result = [p / version / f"{p.name}-{version}.jar" for p in dirs]
    if jvm_jar:
        result[MODULES.index("jvm")] = jvm_jar.resolve()
    result.extend(bazel_bin / "benchmarks/plans" / f"lib{p}.jar" for p in PLANS)
    for path in result:
        print(path.name, hashlib.sha256(path.read_bytes()).hexdigest())
    return result


def check_initialization(report):
    """Fail a smoke run if plan metadata was lost while packaging a jar."""
    wanted = {
        "dev.elide.truffledata.bench.plans.JvmRecord",
        "dev.elide.truffledata.bench.plans.JvmContract",
        "dev.elide.truffledata.bench.plans.V8Record",
        "dev.elide.truffledata.bench.plans.V8Contract",
        "dev.elide.truffledata.jvm.JvmSerialization$Plan",
        "dev.elide.truffledata.jvm.JvmSerialization$Layout",
        "dev.elide.truffledata.v8.V8$Plan",
        "dev.elide.truffledata.v8.V8$Key",
    }
    with report.open() as f:
        for row in csv.reader(f, skipinitialspace=True):
            if len(row) >= 2 and row[1] == "BUILD_TIME":
                wanted.discard(row[0])
    if wanted:
        raise ValueError(f"Expected build-time initialization for {sorted(wanted)}")


def build(args):
    OUT.mkdir(parents=True, exist_ok=True)
    if not args.built:
        subprocess.run(
            [
                "bazelisk",
                "build",
                "--config=local",
                *[f"//tools/release:{m}_binary" for m in MODULES],
                *[f"//benchmarks/plans:{p}" for p in PLANS],
            ],
            check=True,
            cwd=ROOT,
        )
    jars = artifacts(args.version, args.jvm_jar, args.bazel_bin.resolve()) + [
        peer(k, v) for k, v in PEERS.items()
    ]
    classes = OUT / "classes"
    meta = classes / "META-INF/native-image/bench/serialization"
    meta.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(
        HERE / "reachability-metadata.json", meta / "reachability-metadata.json"
    )
    shutil.copytree(HERE / "kryo", meta.parent / "kryo", dirs_exist_ok=True)
    cp = os.pathsep.join(map(str, [classes, *jars]))
    jdk = Path(os.environ["JAVA_HOME"]) / "bin"
    subprocess.run(
        [
            jdk / "javac",
            "-proc:none",
            "-cp",
            cp,
            "-d",
            classes,
            *sorted(HERE.glob("*.java")),
        ],
        check=True,
    )
    wire = OUT / "wire"
    if not args.probe:
        subprocess.run(["node", HERE / "node.mjs", "--fixtures", wire], check=True)
    smoke = "java-smoke" if args.probe else "smoke"
    java = [jdk / "java", "-Xmx256m", "-cp", cp, MAIN, "jvm"]
    native = [OUT / "bench", "-Xmx256m", "svm"]
    subprocess.run([*java, "0", wire, smoke], check=True)
    reports = OUT / "reports"
    pattern = "class_initialization_report_*.csv"
    previous = set(reports.glob(pattern))
    subprocess.run(
        [
            jdk / "native-image",
            "-O2",
            "-march=compatibility",
            "--parallelism=3",
            "-J-Xmx3g",
            "--gc=serial",
            "--initialize-at-build-time=bench.ForyPeer",
            "-H:+UnlockExperimentalVMOptions",
            "-H:+PrintClassInitialization",
            "-H:-UnlockExperimentalVMOptions",
            "-cp",
            cp,
            "-o",
            native[0],
            MAIN,
        ],
        check=True,
    )
    (report,) = set(reports.glob(pattern)) - previous
    check_initialization(report)
    subprocess.run([*native, "0", wire, smoke], check=True)
    return native, java


def read_samples(directory, *, peers=(), forks=3, runtimes=("svm", "jvm")):
    data = {}
    lengths = {}
    if peers:
        files = (PROBE_FILE,)
        engines = {"java": ("plan", *peers)}
    else:
        # Earlier captures omit plans, so their rotation has one fewer position.
        with (directory / "samples.csv").open() as f:
            planned = any(row["engine"] == "plan" for row in csv.DictReader(f))
        implementations = ("td", "plan") if planned else ("td",)
        files = ("samples.csv", "node.csv")
        engines = {"java": implementations + JAVA_ENGINES[1:], "v8": implementations}
    for name in files:
        with (directory / name).open() as f:
            for row in csv.DictReader(f):
                runtime, shape, op = row["runtime"], row["case"], row["op"]
                fmt = row.get("format", "v8")
                engine = row.get("engine", "node")
                fork, r = int(row["fork"]), int(row["round"])
                size = int(row["bytes"])
                elapsed, count = int(row["elapsed_ns"]), int(row["count"])
                ns = float(row["ns_per_op"])
                key = (runtime, fmt, shape, op, engine)
                protocol = engine if engine in ("kryo", "fory") else fmt
                group = data.setdefault(key, {})
                if (
                    (fork, r) in group
                    or fmt not in engines
                    or size <= 0
                    or elapsed < 80_000_000
                    or count <= 0
                    or ns != elapsed / count
                    or size != lengths.setdefault((protocol, shape), size)
                ):
                    raise ValueError(f"Inconsistent sample {row}")
                if name != "node.csv":
                    order = engines[fmt]
                    position = (order.index(engine) - fork - r) % len(order)
                    if position != int(row["position"]):
                        raise ValueError(f"Incorrect pairing order {row}")
                alloc = row.get("allocated_bytes_per_op")
                group[fork, r] = (ns, float(alloc) if alloc else None)
    expected = {
        (runtime, fmt, shape, op, engine)
        for fmt in engines
        for runtime in (runtimes if fmt == "java" else (*runtimes, "node"))
        for engine in (("node",) if runtime == "node" else engines[fmt])
        for shape in (JAVA_SHAPES if fmt == "java" else SHAPES)
        for op in ("decode", "encode")
    }
    samples = {(fork, r) for fork in range(forks) for r in range(8)}
    if data.keys() != expected or any(g.keys() != samples for g in data.values()):
        raise ValueError(
            f"Expected {forks} fork(s) and eight rounds for every engine and case"
        )
    return data, lengths


def summarize(directory, *, peers=(), forks=3, runtimes=("svm", "jvm")):
    data, lengths = read_samples(directory, peers=peers, forks=forks, runtimes=runtimes)
    planned = any(key[-1] == "plan" for key in data)
    primary = "plan" if planned else "td"
    label, short = ("Plan", "Plan") if planned else ("TruffleData", "TD")

    def stats(group):
        times, allocations = zip(*group.values())
        result = f"{median(times):,.0f}"
        if None not in allocations:
            result += f" / {median(allocations):,.0f}"
        return result

    def paired(td, peer):
        ratios = {k: peer[k][0] / td[k][0] for k in td}
        result = f"{median(ratios.values()):.2f}"
        if forks == 1:
            return result
        per_fork = [median(ratios[f, r] for r in range(8)) for f in range(forks)]
        return f"{result} ({min(per_fork):.2f}–{max(per_fork):.2f})"

    if peers:
        for runtime in runtimes:
            print(f"\n### Java probe on {runtime.upper()} ({forks} fork(s))\n")
            print(
                "| Case | Op | Plan bytes | Plan ns / B | Peer | Peer bytes | Peer ns / B | Peer / Plan |"
            )
            print("| --- | --- | ---: | ---: | --- | ---: | ---: | ---: |")
            for shape in JAVA_SHAPES:
                for op in ("decode", "encode"):
                    plan = data[runtime, "java", shape, op, "plan"]
                    for engine in peers:
                        other = data[runtime, "java", shape, op, engine]
                        protocol = engine if engine in ("kryo", "fory") else "java"
                        print(
                            f"| {shape} | {op} | {lengths['java', shape]} | {stats(plan)} "
                            f"| {engine} | {lengths[protocol, shape]} | {stats(other)} | {paired(plan, other)} |"
                        )
        return

    for runtime in runtimes:
        if planned:
            print(f"\n### Build-time plans on {runtime.upper()}\n")
            print(
                "| Format | Case | Bytes | Op | Runtime ns / B | Plan ns / B | Runtime / Plan |"
            )
            print("| --- | --- | ---: | --- | ---: | ---: | ---: |")
            for fmt, shapes in (("java", JAVA_SHAPES), ("v8", SHAPES)):
                for shape in shapes:
                    for op in ("decode", "encode"):
                        td = data[runtime, fmt, shape, op, "td"]
                        plan = data[runtime, fmt, shape, op, "plan"]
                        print(
                            f"| {fmt} | {shape} | {lengths[fmt, shape]} | {op} | "
                            f"{stats(td)} | {stats(plan)} | {paired(plan, td)} |"
                        )
        print(f"\n### Java object streams on {runtime.upper()}\n")
        print(
            f"| Case | Bytes | Op | {label} | SmallRye | SmallRye / {short} | JDK | JDK / {short} |"
        )
        print("| --- | ---: | --- | ---: | ---: | ---: | ---: | ---: |")
        for shape in JAVA_SHAPES:
            for op in ("decode", "encode"):
                td, sr, jdk = (
                    data[runtime, "java", shape, op, e]
                    for e in (primary, "smallrye", "jdk")
                )
                print(
                    f"| {shape} | {lengths['java', shape]} | {op} | {stats(td)} | {stats(sr)} "
                    f"| {paired(td, sr)} | {stats(jdk)} | {paired(td, jdk)} |"
                )
        print(f"\n### Registered binary codecs on {runtime.upper()}\n")
        print(
            f"| Case | Op | {short} bytes | {label} | Kryo bytes | Kryo | Kryo / {short} | Fory bytes | Fory | Fory / {short} |"
        )
        print("| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")
        for shape in JAVA_SHAPES:
            for op in ("decode", "encode"):
                td, kryo, fory = (
                    data[runtime, "java", shape, op, e]
                    for e in (primary, "kryo", "fory")
                )
                print(
                    f"| {shape} | {op} | {lengths['java', shape]} | {stats(td)} "
                    f"| {lengths['kryo', shape]} | {stats(kryo)} | {paired(td, kryo)} "
                    f"| {lengths['fory', shape]} | {stats(fory)} | {paired(td, fory)} |"
                )
    print("\n### V8 serialization\n")
    print(f"| Case | Bytes | Op | {label} SVM | {label} JVM | Node ns |")
    print("| --- | ---: | --- | ---: | ---: | ---: |")
    for shape in SHAPES:
        for op in ("decode", "encode"):
            svm, jvm = (data[rt, "v8", shape, op, primary] for rt in ("svm", "jvm"))
            node = data["node", "v8", shape, op, "node"]
            print(
                f"| {shape} | {lengths['v8', shape]} | {op} | {stats(svm)} "
                f"| {stats(jvm)} | {stats(node)} |"
            )


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--jvm-jar", type=Path, help="override the JVM codec jar for local comparisons"
    )
    parser.add_argument(
        "--bazel-bin",
        type=Path,
        default=ROOT / "bazel-bin",
        help="location of existing Bazel outputs with --built",
    )
    parser.add_argument("--summary", type=Path, metavar="DIR")
    parser.add_argument("--built", action="store_true", help="reuse local Bazel jars")
    parser.add_argument(
        "--version", help="choose among multiple local release jar versions"
    )
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument(
        "--smoke", action="store_true", help="build and verify fixtures only"
    )
    modes.add_argument(
        "--probe",
        type=int,
        nargs="?",
        const=1,
        choices=(1, 3),
        help="time Java plans against Kryo on Native Image for one or three forks",
    )
    parser.add_argument(
        "--probe-peers",
        help="comma-separated probe peers: td,smallrye,jdk,kryo,fory,session",
    )
    parser.add_argument(
        "--probe-jvm", action="store_true", help="also time probe forks on HotSpot"
    )
    args = parser.parse_args()
    if args.probe:
        peers = tuple(
            (args.probe_peers if args.probe_peers is not None else "kryo").split(",")
        )
        if len(set(peers)) != len(peers) or not set(peers).issubset(
            (*JAVA_ENGINES, "session")
        ):
            parser.error(
                "--probe-peers requires distinct names from "
                + ",".join((*JAVA_ENGINES, "session"))
            )
        runtimes = ("svm", "jvm") if args.probe_jvm else ("svm",)
        if not args.summary:
            commands = build(args)
            with (OUT / PROBE_FILE).open("w") as f:
                print(HEADER, file=f, flush=True)
                for fork in range(args.probe):
                    for cmd in commands[: len(runtimes)]:
                        subprocess.run(
                            [*cmd, str(fork), OUT / "wire", "probe", ",".join(peers)],
                            stdout=f,
                            check=True,
                        )
        summarize(args.summary or OUT, peers=peers, forks=args.probe, runtimes=runtimes)
        return
    if args.probe_peers is not None or args.probe_jvm:
        parser.error("--probe-peers and --probe-jvm require --probe")
    if args.summary:
        summarize(args.summary)
        return
    commands = build(args)
    if args.smoke:
        return
    with (OUT / "node.csv").open("w") as f:
        subprocess.run(["node", HERE / "node.mjs"], stdout=f, check=True)
    with (OUT / "samples.csv").open("w") as f:
        print(HEADER, file=f, flush=True)
        for fork in range(3):
            for cmd in commands:
                subprocess.run([*cmd, str(fork), OUT / "wire"], stdout=f, check=True)
    summarize(OUT)


if __name__ == "__main__":
    main()
