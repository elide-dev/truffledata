"""Build single-codec Native Images for fixed-work peak RSS measurements."""

import argparse
import os
from pathlib import Path
import shutil
import subprocess

from run import HERE, MAIN, MODULES, OUT, PEERS, PLANS, artifacts, peer


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--bazel-bin", type=Path, default=Path("bazel-bin"))
    parser.add_argument("--version")
    parser.add_argument("--jvm-jar", type=Path)
    args = parser.parse_args()
    jars = artifacts(args.version, args.jvm_jar, args.bazel_bin.resolve())
    deps = {coord: peer(coord, sha) for coord, sha in PEERS.items()}
    kryo = [
        jar
        for coord, jar in deps.items()
        if coord.startswith(("com.esotericsoftware:", "org.objenesis:"))
    ]
    td = [jars[MODULES.index(name)] for name in ("core", "jvm")]
    td.extend(
        jars[len(MODULES) + PLANS.index(name)] for name in ("jvm", "jvm_contract")
    )
    out = OUT / "rss"
    classes = out / "classes"
    fixtures = out / "fixtures"
    classes.mkdir(parents=True, exist_ok=True)
    fixtures.mkdir(exist_ok=True)
    jdk = Path(os.environ["JAVA_HOME"]) / "bin"

    def cp(paths):
        return os.pathsep.join(map(str, [classes, *paths]))

    # Generate trusted, cross-checked streams once outside the measured processes.
    full = cp([*jars, *deps.values()])
    subprocess.run(
        [
            jdk / "javac",
            "-proc:none",
            "-cp",
            full,
            "-d",
            classes,
            *sorted(HERE.glob("*.java")),
        ],
        check=True,
    )
    subprocess.run(
        [jdk / "java", "-cp", full, MAIN, "jvm", "0", fixtures, "fixtures"], check=True
    )
    meta = out / "metadata"
    shutil.copytree(
        HERE / "kryo", meta / "META-INF/native-image/bench/kryo", dirs_exist_ok=True
    )
    for name, entry, paths in (
        ("plan", "Planned", td),
        ("kryo", "Registered", [*kryo, meta]),
    ):
        subprocess.run(
            [
                jdk / "native-image",
                "-O2",
                "-march=compatibility",
                "--parallelism=3",
                "-J-Xmx3g",
                "--gc=serial",
                "-cp",
                cp(paths),
                "-o",
                out / name,
                "bench.RssBench$" + entry,
            ],
            check=True,
        )


if __name__ == "__main__":
    main()
