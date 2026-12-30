import json
from pathlib import Path
from types import SimpleNamespace
import tempfile
import unittest
from unittest.mock import patch

import bench
from bench import instructions, memory_config, ROOT


class PreparationTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.output = self.root / "build/simulation"
        self.cases = self.root / "benchmarks/cases.json"
        self.cases.parent.mkdir()
        self.cases.write_text('[{"name":"plan-example"}]')
        self.source = self.root / "MODULE.bazel"
        self.source.write_text("module")
        self.commit = "a" * 40
        self.commands = []
        mocks = patch.multiple(bench, ROOT=self.root, OUTPUT=self.output, run=self.fake_run)
        mocks.start()
        self.addCleanup(mocks.stop)
        host = patch.object(bench, "platform")
        self.host = host.start()
        self.addCleanup(host.stop)
        self.host.system.return_value = "Linux"
        self.host.machine.return_value = "x86_64"

    def fake_run(self, command, **kwargs):
        self.commands.append(command)
        if command[:2] == ["git", "ls-files"]:
            return SimpleNamespace(stdout=b"MODULE.bazel\0benchmarks/cases.json\0")
        if command == ["git", "rev-parse", "HEAD"]:
            return SimpleNamespace(stdout=self.commit + "\n")
        if command[:2] == ["bazel", "build"]:
            return
        if command[:2] == ["bazel", "cquery"]:
            files = ["plan_measurement"]
            if "//benchmarks:simulation" in command[-2]:
                files.append("truffledata-simulation")
            for name in files:
                (self.root / name).write_text(name)
            return SimpleNamespace(stdout="\n".join(files) + "\n")
        self.fail(f"Unexpected command {command}")

    def test_prepare_only_local_mac_plans(self):
        self.host.system.return_value = "Darwin"
        self.host.machine.return_value = "arm64"
        bench.main(["prepare-plans"])
        flags = ["--config=local", "--strategy=Javac=sandboxed", "--strategy=JavacTurbine=sandboxed"]
        self.assertEqual([cmd for cmd in self.commands if cmd[0] == "bazel"], [
            ["bazel", "build", *flags, "//benchmarks:plans_native"],
            ["bazel", "cquery", *flags, "set(//benchmarks:plans_native)", "--output=files"],
        ])
        plan = self.output / "plan_measurement"
        self.assertTrue(plan.stat().st_mode & 0o111)
        self.assertEqual(json.loads((self.output / "prepared.json").read_text()), {
            "platform": "macos-arm64", "commit": self.commit, "mode": "native-aot",
            "build_system": "bazel", "sources_sha256": bench.inputs(),
            "plan_binary_sha256": bench.digest(plan), "cases_sha256": bench.digest(self.cases),
        })
        self.assertFalse((self.output / "plan-memory.yml").exists())

    def test_prepare_rejects_source_drift(self):
        self.host.system.return_value = "Darwin"
        self.host.machine.return_value = "arm64"
        with patch.object(bench, "inputs", side_effect=["before", "after"]):
            with self.assertRaisesRegex(ValueError, "Inputs changed"):
                bench.main(["prepare-plans"])
        self.assertFalse((self.output / "prepared.json").exists())

    def test_restore_relocates_memory_config_and_repairs_modes(self):
        bench.main(["prepare"])
        self.commands.clear()
        relocated = self.root / "worker"
        self.output.rename(relocated)
        for name in ("truffledata-simulation", "plan_measurement"):
            (relocated / name).chmod(0o644)
        with patch.object(bench, "OUTPUT", relocated):
            bench.main(["restore"])
        for name in ("truffledata-simulation", "plan_measurement"):
            self.assertEqual((relocated / name).stat().st_mode & 0o777, 0o755)
        jobs = json.loads((relocated / "plan-memory.yml").read_text())["benchmarks"]
        self.assertEqual(jobs[0]["exec"], f"{relocated}/truffledata-simulation --process plan-example")
        self.assertTrue(all(cmd[0] == "git" for cmd in self.commands))

    def test_restore_checks_all_identity_fields_before_chmod(self):
        bench.main(["prepare"])
        path = self.output / "prepared.json"
        original = json.loads(path.read_text())
        plan = self.output / "plan_measurement"
        plan.chmod(0o644)
        for key in ("platform", "commit", "sources_sha256", "binary_sha256", "plan_binary_sha256",
                    "cases_sha256", "mode", "build_system"):
            with self.subTest(key=key):
                path.write_text(json.dumps({**original, key: "wrong"}))
                with self.assertRaisesRegex(ValueError, key):
                    bench.main(["restore"])
                self.assertFalse(plan.stat().st_mode & 0o111)

    def test_hardware_commands_require_matching_host(self):
        with self.assertRaisesRegex(ValueError, "macOS"):
            bench.main(["prepare-plans"])
        for system, machine in (("Darwin", "x86_64"), ("Linux", "aarch64")):
            self.host.system.return_value = system
            self.host.machine.return_value = machine
            with self.assertRaisesRegex(ValueError, "Linux"):
                bench.main(["restore"])
        self.assertFalse(self.commands)


class MeasurementTest(unittest.TestCase):
    def test_only_named_region_counts(self):
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            path = folder / "profile.out"
            path.write_text("part: 1\nevents: Ir Dr\ntotals: 9999 5\n"
                            "part: 2\ndesc: Trigger: Client Request: target\nevents: Ir Dr\ntotals: 120 7\n"
                            "part: 3\nevents: Ir Dr\ntotals: 8888 4\n")
            self.assertEqual(instructions(folder, "target"), 120)
            with self.assertRaises(ValueError):
                instructions(folder, "missing")
            (folder / "duplicate.out").write_text(path.read_text())
            with self.assertRaises(ValueError):
                instructions(folder, "target")

    def test_invalid_counters_fail(self):
        for counters in ("0", "-1", "1 2"):
            with tempfile.TemporaryDirectory() as directory:
                folder = Path(directory)
                (folder / "profile.out").write_text(
                    "part: 1\ndesc: Trigger: Client Request: target\nevents: Ir\ntotals: " + counters + "\n")
                with self.assertRaises(ValueError):
                    instructions(folder, "target")

    def test_memory_config_keeps_plans_and_adds_all_arrow_cases(self):
        cases = json.loads((ROOT / "benchmarks/cases.json").read_text())
        jobs = memory_config("simulate", cases)["benchmarks"]
        self.assertEqual(len(jobs), 14 + 12)
        self.assertEqual(
            {j["name"]: j["exec"] for j in jobs},
            {"process-" + case["name"]: "simulate --process " + case["name"]
             for case in cases if case["name"].startswith(("plan-", "arrow-"))})

    def test_case_manifest(self):
        cases = json.loads((ROOT / "benchmarks/cases.json").read_text())
        self.assertEqual(len(cases), 66)
        self.assertEqual(len({case["name"] for case in cases}), 66)
        self.assertEqual(
            {case["name"] for case in cases if case["name"].startswith("arrow-")},
            {f"arrow-{fixture}-{stage}" for fixture in ("ascii", "mixed", "long", "varied")
             for stage in ("decode", "scan", "encode")})
        for case in cases:
            self.assertGreater(case["checksum"], 0)
            self.assertRegex(case["name"], r"^[a-z0-9-]+$")


if __name__ == "__main__":
    unittest.main()
