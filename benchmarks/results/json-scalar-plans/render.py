"""Render the same-image scalar shard captured by //benchmarks/comparison:json_typed_pair."""
import os
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
sys.path.insert(0, str(ROOT / "tools/bench"))
from cards import Card, Panel, render
from plot_cards import Data, load_json, rows_for

data = Data(HERE)
load_json(data)
prefix = ("json", 4, "json-scalar")
engines = [("Runtime plan", "simdjson-typed"), ("Build-time plan", "simdjson-static")]
fresh = [("Runtime plan", "simdjson-typed-open"), ("Build-time plan", "simdjson-static-open")]
stock = [("Gson streaming", "gson-stream")]
ours = {engine for _, engine in engines + fresh}


def panel(title, stage, metric, unit, variants):
    rows = rows_for(data, (*prefix, stage), variants, metric, ours)
    return Panel(title, unit, rows)


card = Card("json-plan-comparison", "Build-time plans · JSON", "The same 32 typed JSON records",
            "Every engine parses the same UTF-8 inputs and reads the integer, double and boolean. Property order alternates.",
            [panel("Reuse one plan · decode + read", "ingest", "ns_per_row", "ns / record", engines + stock),
             panel("Open a plan per record · decode + read", "ingest", "ns_per_row", "ns / record", fresh),
             panel("Reuse one plan · compiled reads", "peak", "ns_per_row", "ns / retained record", engines + stock),
             panel("Decode + read · Java heap", "ingest", "allocated_bytes_per_row", "B / record",
                   [("Reuse · " + name, engine) for name, engine in engines] +
                   [("Open · " + name, engine) for name, engine in fresh] + stock)],
            columns=2, notes=[
                "Runtime planning compiles the schema. Build-time planning binds its precomputed layout. Both use the same native simdjson decoder.",
                "Gson streaming decodes into a Java record. Its retained-read control uses the record getters.",
                "Bars show the median of six fresh process medians. Whiskers span all six. Java heap excludes native allocations.",
                f"One pinned Linux amd64 CPU · {next(iter(data.models))} · Native Image O2 · Serial GC · no PGO.",
            ], source=f"json_typed_pair · shard 4 · checksum 35,984 · image {data.images['json'][:12]}")
out = ROOT / "docs/images" / HERE.name
out.mkdir(parents=True, exist_ok=True)
os.environ["SOURCE_DATE_EPOCH"] = "1795996800"
for theme in ("light", "dark"):
    (out / f"{card.slug}-{theme}.svg").write_text(render(card, theme))
