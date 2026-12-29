"""Stage matched HTTP benchmark source trees with 2, 4 and 8 inline fields."""

import argparse
import hashlib
import json
from pathlib import Path
import shutil


ROOT = Path(__file__).resolve().parents[2]
HTTP = ROOT / "benchmarks/http"
NATIVE = ROOT / "http/native"
LIB = NATIVE / "src/lib.rs"
CAPACITIES = (2, 4, 8)
ORIGINAL = b"fields: smallvec::SmallVec<[(Span, Span); 4]>,"


def stage(output):
    for name in ("incremental", "incremental_swap", "reparse", "reparse_swap", "data"):
        if not (HTTP / "src" / f"{name}.rs").is_file():
            raise FileNotFoundError(
                f"Missing {name}.rs. Run benchmarks/http/extract.py first."
            )
    sources = [
        HTTP / "Cargo.toml",
        HTTP / "Cargo.lock",
        HTTP / "run.sh",
        HTTP / "profile.sh",
        HTTP / "StaticProbe.java",
        HTTP / "probe.h",
        HTTP.parent / "comparison/FixedWork.java",
        *sorted((HTTP / "src").glob("*.rs")),
        NATIVE / "Cargo.toml",
        *sorted((NATIVE / "src").glob("*.rs")),
    ]
    # Freeze even the ignored, extracted Bemo sources before staging any arm.
    snapshot = {source: source.read_bytes() for source in sources}
    if snapshot[LIB].count(ORIGINAL) != 2:
        raise ValueError(
            "Expected two inline field declarations, one in Parser and one in Head"
        )

    output.mkdir(parents=True, exist_ok=True)
    if any(output.iterdir()):
        raise FileExistsError(f"Use an empty output directory: {output}")
    hashes = {}
    for capacity in CAPACITIES:
        tree = output / str(capacity)
        for source, data in snapshot.items():
            if source == LIB:
                data = data.replace(
                    ORIGINAL, ORIGINAL.replace(b"4", str(capacity).encode())
                )
            target = tree / source.relative_to(ROOT)
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
            shutil.copymode(source, target)
            hashes[str(target.relative_to(output))] = hashlib.sha256(data).hexdigest()
    (output / "sources.json").write_text(
        json.dumps(hashes, indent=2, sort_keys=True) + "\n"
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="New or empty staging directory")
    stage(parser.parse_args().output)
