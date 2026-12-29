import csv
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from plan_metrics import (
    cohort, hardware_host, inventory, main, readme_table, validate, verify_prepared, walltime_results,
)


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

    def test_hardware_identity_and_runner_labels(self):
        env = dict(RUNNER_NAME="lab", TD_HWBENCH="linux-amd64-hwbench")
        with patch.dict(os.environ, env), patch("os.cpu_count", return_value=8):
            with patch("platform.system", return_value="Linux"), patch("platform.machine", return_value="x86_64"):
                with patch.object(Path, "read_text", return_value="model name\t: AMD Ryzen\n"):
                    machine = hardware_host()
                self.assertEqual(machine, dict(target="linux-amd64", runner="lab", cpu="AMD Ryzen", cores=8))
                for key, value in (("runner", "other"), ("cpu", "new"), ("cores", 16)):
                    self.assertNotEqual(cohort(machine), cohort({**machine, key: value}))
            with patch("platform.system", return_value="Darwin"), patch("platform.machine", return_value="arm64"):
                with self.assertRaisesRegex(ValueError, "dedicated benchmark host"):
                    hardware_host()
                os.environ["TD_HWBENCH"] = "macos-arm64-hwbench"
                with patch("subprocess.check_output", return_value="Apple M5 Ultra\n"):
                    mac = hardware_host()
                    self.assertEqual(mac["cpu"], "Apple M5 Ultra")
                    self.assertTrue(cohort(mac).startswith("macos-arm64-"))
                    del os.environ["RUNNER_NAME"]
                    with self.assertRaisesRegex(ValueError, "runner name"):
                        hardware_host()

    def test_rejects_stale_and_cross_platform_images(self):
        manifest = dict(platform="linux-amd64", commit="abc", sources_sha256="src", plan_binary_sha256="bin")
        machine = dict(target="linux-amd64")
        with tempfile.TemporaryDirectory() as tmp, patch("plan_metrics.OUTPUT", Path(tmp)), \
                patch("plan_metrics.prepared_manifest", return_value=manifest) as current:
            for key in manifest:
                with self.subTest(key=key):
                    (Path(tmp) / "prepared.json").write_text(json.dumps({**manifest, key: "different"}))
                    with self.assertRaisesRegex(ValueError, key):
                        verify_prepared(machine)
                    current.assert_called_with(machine["target"])

    def test_codspeed_retains_noisy_cases_and_all_raw_rounds(self):
        machine = dict(target="macos-arm64", cpu="Apple M5", runner="studio", cores=8)
        manifest = dict(platform=machine["target"], commit="abc", sources_sha256="src", plan_binary_sha256="bin")
        rows = []
        for fork, elapsed in enumerate((100, 103, 106, 109, 118)):
            for row in self.rows:
                ns = elapsed if row["format"] == "json" else 100
                rows.append(dict(row, fork=fork, elapsed_ns=row["rows"] * (ns + row["round"] - 3)))
        validate(rows, 5)
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            env = dict(CODSPEED_RUNNER_MODE="walltime", CODSPEED_PROFILE_FOLDER=tmp)
            with patch.dict(os.environ, env), patch("sys.argv", ["plan_metrics.py", "codspeed"]), \
                    patch("plan_metrics.OUTPUT", out), patch("plan_metrics.hardware_host", return_value=machine), \
                    patch("plan_metrics.verify_prepared", return_value=manifest), \
                    patch("plan_metrics.capture", return_value=rows) as capture:
                main()
                capture.assert_called_once_with(out / "plan_measurement", 5)
            with (out / "plan-rounds.csv").open() as raw:
                samples = list(csv.DictReader(raw))
            validate(samples, 5)
            self.assertEqual([int(r["elapsed_ns"]) for r in samples], [r["elapsed_ns"] for r in rows])
            hardware = json.loads((out / "hardware.json").read_text())
            self.assertEqual(hardware["cohort"], cohort(machine))
            self.assertEqual(len(hardware["cases"]), 28)
            flagged = [item for item in hardware["cases"] if item["noisy"]]
            self.assertEqual(len(flagged), 4)
            self.assertEqual(flagged[0]["fork_ns_per_row"], [100, 103, 106, 109, 118])
            self.assertAlmostEqual(flagged[0]["relative_mad"], 3 / 106)
            self.assertAlmostEqual(flagged[0]["spread"], 0.18)
            self.assertIn("2.83% | 18.00%", (out / "hardware.md").read_text())
            [result] = (out / "results").glob("*.json")
            published = json.loads(result.read_text())["benchmarks"]
            self.assertEqual(len({item["uri"] for item in published}), 28)
            for item in published:
                self.assertIn(f"::{cohort(machine)}/", item["uri"])
                self.assertEqual(item["stats"]["rounds"], 35)
