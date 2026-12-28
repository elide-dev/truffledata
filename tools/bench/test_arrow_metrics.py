import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from arrow_metrics import main, walltime_results


def report(mode="default"):
    pair = dict(td=dict(iterations=2, elapsed_ns=[2, 4, 6, 8, 10]),
                stock=dict(iterations=2, elapsed_ns=[4, 8, 12, 16, 20]))
    stages = {stage: dict(pairs=[pair] * 3) for stage in ("decode", "scan", "encode")}
    return dict(stock_validation=mode, smoke=False, results=[
        dict(fixture="varied", rows=rows, stages=stages) for rows in (32, 1024)
    ])


class ArrowMetricsTest(unittest.TestCase):
    def test_distinct_engines_sizes_and_validation_per_stream(self):
        cases = [case for mode in ("default", "full")
                 for case in walltime_results(report(mode))["benchmarks"]]
        self.assertEqual(len({c["uri"] for c in cases}), 24)
        for case in cases:
            stats = case["stats"]
            self.assertEqual(stats["median_ns"], 3 if "-td[" in case["uri"] else 6)
            self.assertEqual(stats["iter_per_round"], 2)
            self.assertEqual(stats["rounds"], 15)
            self.assertEqual(stats["warmup_iters"], 6)

    def test_reject_smoke_and_duplicates(self):
        data = report()
        with self.assertRaises(ValueError):
            walltime_results(dict(data, smoke=True))
        with self.assertRaises(ValueError):
            walltime_results(dict(data, results=data["results"] * 2))

    def test_adapter_writes_one_local_result_after_pair(self):
        with tempfile.TemporaryDirectory() as folder:
            output = Path(folder) / "pair.json"
            args = ["arrow_metrics.py", "td", "stock", "--output", str(output)]
            env = dict(CODSPEED_RUNNER_MODE="walltime", CODSPEED_PROFILE_FOLDER=folder)
            with patch.dict(os.environ, env), patch("sys.argv", args), patch("runpy.run_path") as run:
                run.side_effect = lambda *a, **kw: output.write_text(json.dumps(report()))
                main()
                run.assert_called_once()
            [result] = (Path(folder) / "results").glob("*.json")
            self.assertEqual(json.loads(result.read_text()), walltime_results(report()))
