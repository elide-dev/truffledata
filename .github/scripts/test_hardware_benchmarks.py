"""Keep timing off shared CI machines and remote test executors."""
from pathlib import Path
import unittest

WORKFLOWS = Path(__file__).resolve().parents[1] / "workflows"


class BenchmarkHostsTest(unittest.TestCase):
    def test_only_trusted_hardware_jobs_measure(self):
        workflow = (WORKFLOWS / "benchmarks.yml").read_text()
        hosted, hardware = workflow.split("\n  measure:\n")
        self.assertIn("bench.py smoke", hosted)
        self.assertIn("jit_gate.py", hosted)
        self.assertNotIn("CodSpeedHQ/action", hosted)
        self.assertNotIn("bench.py run", hosted)
        self.assertIn("vars.TRUFFLEDATA_PAUSE_HWBENCH != 'true' && (", hardware)
        self.assertIn("github.event.pull_request.head.repo.full_name == github.repository", hardware)
        self.assertIn('["OWNER","MEMBER","COLLABORATOR"]', hardware)
        self.assertIn("github.event.pull_request.author_association", hardware)
        self.assertIn("host: [linux-amd64-hwbench, macos-arm64-hwbench]", hardware)
        self.assertIn("runs-on: ${{ matrix.host }}", hardware)
        self.assertIn("TD_HWBENCH: ${{ matrix.host }}", hardware)
        self.assertNotIn("configure-buildbuddy", hardware)
        self.assertNotIn("sudo rm", hardware)
        self.assertIn("name: linux-benchmark-inputs", hosted)
        self.assertIn("name: linux-benchmark-inputs", hardware)
        self.assertLess(hardware.index("bench.py restore"), hardware.index("mode: walltime"))
        self.assertLess(hardware.index("bench.py prepare-plans"), hardware.index("sleep 90"))
        self.assertLess(hardware.index("sleep 90"), hardware.index("mode: walltime"))
        steps = hardware.split("      - name: ")
        for mode in ("simulation", "memory", "walltime"):
            step, = (step for step in steps if f"mode: {mode}" in step)
            if mode == "walltime":
                self.assertNotIn("if: matrix.host", step)
            else:
                self.assertIn("if: matrix.host == 'linux-amd64-hwbench'", step)

    def test_linux_payload_timers_run_locally(self):
        workflow = (WORKFLOWS / "comparison.yml").read_text()
        self.assertIn("runs-on: linux-amd64-hwbench", workflow)
        self.assertIn("bazel test --config=local --strategy=TestRunner=local", workflow)
        self.assertIn("--nocache_test_results", workflow)
        self.assertIn("tools/bench/payloads.sh", workflow)
        self.assertNotIn("ubuntu-", workflow)
