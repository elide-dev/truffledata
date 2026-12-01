"""Render the November 30 static-plan capture with the release README card renderer."""
import csv
import json
import os
from pathlib import Path
import statistics
import sys

EVIDENCE = Path(__file__).resolve().parent
ROOT = EVIDENCE.parents[2]
sys.path.insert(0, str(ROOT / "tools/bench"))
from cards import Card, Panel, Row, render
from plan_metrics import FORMAT_NAMES, fork_medians, validate


def main():
    with (EVIDENCE / "rounds.csv").open() as source:
        rounds = list(csv.DictReader(source))
    validate(rounds, 5)
    medians = fork_medians(rounds)
    cards = []
    stages = [("decode-read", "Decode + read"), ("retained-read", "Retained read")]
    for metric, slug, title, unit, digits in [
        ("elapsed_ns", "wall", "Wall time per row", "ns / row", 1),
        ("heap_bytes", "heap", "Java heap allocation per row", "B / row", 0),
    ]:
        panels = []
        for stage, label in stages:
            shared_max = max(max(medians[fmt, stage, mode, metric])
                             for fmt in FORMAT_NAMES for mode in ("false", "true"))
            for compiled, mode in [("false", "guest JIT off"), ("true", "guest JIT on")]:
                rows = []
                for fmt, name in FORMAT_NAMES.items():
                    values = medians[fmt, stage, compiled, metric]
                    value = statistics.median(values)
                    rows.append(Row(name, value, min(values), max(values), ours=True,
                                    text=f"{value:,.{digits}f}"))
                panels.append(Panel(f"{label} · {mode}", unit, rows, axis_max=shared_max))
        cards.append(Card(slug, "Build-time plans · Native Image", title,
                          "One numeric ID per row. Retained reads alternate between two open results.",
                          panels, columns=2, notes=[
                              "Apple M5 Max · macOS arm64 · O2 · Serial GC · no PGO.",
                              "Bars show the median of five process medians. Whiskers span those five medians.",
                          ], source="2026-11-30 · rounds.csv"))

    counts = json.loads((EVIDENCE / "callgrind/counts.json").read_text())
    panels = []
    for stage, label in stages:
        rows = []
        for fmt, name in FORMAT_NAMES.items():
            case = counts["cases"][f"plan-{fmt}-{stage}"]
            value = case["instructions"] / 2048
            if case["instructions_per_row"] != value or case["checksum"] != 32640:
                raise ValueError(f"Invalid CPU counters for {fmt} {stage}")
            rows.append(Row(name, value, value, value, ours=True, text=f"{value:,.1f}"))
        panels.append(Panel(label, "instructions / row", rows))
    cards.append(Card("cpu", "Build-time plans · CPU simulation", "Instructions per row",
                      "Linux amd64 Native Image with guest compilation disabled.", panels, notes=[
                          "Callgrind 3.24.0 counted 2,048 row operations per region. Setup and warmup preceded collection.",
                      ], source="2026-11-30 · callgrind/counts.json"))

    out = ROOT / "docs/images" / EVIDENCE.name
    out.mkdir(parents=True, exist_ok=True)
    os.environ["SOURCE_DATE_EPOCH"] = "1795996800"  # Stable font subset timestamps.
    for card in cards:
        for theme in ("light", "dark"):
            (out / f"{card.slug}-{theme}.svg").write_text(render(card, theme))


if __name__ == "__main__":
    main()
