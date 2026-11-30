import csv
from pathlib import Path
import unittest

from plan_metrics import inventory, readme_table, validate, walltime_results


class PlanMetricsTest(unittest.TestCase):
    def setUp(self):
        self.rows = [
            dict(
                format=fmt,
                stage=stage,
                guest_compiled=jit,
                fork=0,
                round=i,
                rows=(8192 if stage == "decode-read" else 65536),
                elapsed_ns=(8192 if stage == "decode-read" else 65536) * (i + 1),
                heap_bytes=0,
            )
            for fmt, stage in inventory()
            for jit in ("false", "true")
            for i in range(7)
        ]

    def test_complete_inventory_and_normalization(self):
        self.assertEqual(len(inventory()), 14)
        validate(self.rows, 1)
        report = walltime_results(self.rows)
        self.assertEqual(len(report["benchmarks"]), 28)
        stats = report["benchmarks"][0]["stats"]
        self.assertEqual(stats["median_ns"], 4)
        self.assertEqual(stats["total_time"], 28 * stats["iter_per_round"] / 1e9)

    def test_rejects_duplicates_missing_cases_and_bad_counters(self):
        for rows in (
            self.rows[:-1],
            self.rows + self.rows[:1],
            [dict(self.rows[0], heap_bytes=-1), *self.rows[1:]],
        ):
            with self.assertRaises(ValueError):
                validate(rows, 1)

    def test_readme_matches_preserved_capture(self):
        root = Path(__file__).resolve().parents[2]
        evidence = root / "benchmarks/results/static-plan-matrix-20261130"
        with (evidence / "rounds.csv").open() as source:
            rows = list(csv.DictReader(source))
        validate(rows, 5)
        self.assertIn(readme_table(rows), (evidence / "README.md").read_text())
