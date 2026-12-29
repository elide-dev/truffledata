import io
import json
import subprocess
import tempfile
import unittest
from dataclasses import asdict, replace
from pathlib import Path
from unittest.mock import patch

from fixed_profile import (MissingGuestFrame, kernel_samples, leaf_name, main as profile_main,
                           profile, profile_plan, read_memory, run_window)
from fixed_work import METRICS, counters, matrix, scoreboard, select_cases, summarize, winners


class FixedWorkTest(unittest.TestCase):
    def test_wins_need_one_engine_across_all_metrics_rivals_and_forks(self):
        def ratios(time, instructions, rss, upper):
            return {k: dict(td_over_rival=v, paired_range=[v, max(v, upper)])
                    for k, v in zip(METRICS, (time, instructions, rss))}

        good = ratios(.8, .7, .9, .99)
        groups = {"split": {"fast": {"stock": ratios(.5, .7, 1.1, .8)},
                            "small": {"stock": ratios(1.1, .6, .5, .9)}},
                  "all": {"one": {"stock": good, "other": ratios(.9, 1., .8, 1.)},
                          "near": {"stock": ratios(.9, .9, .9, 1.)},
                          "win": {"stock": good, "other": good}}}
        stream = io.StringIO()
        winners(groups, stream)
        self.assertEqual(stream.getvalue().splitlines()[1:], ["split\t-\t-", "all\twin\tnear,win"])
        with self.assertRaises(ValueError):
            winners({"missing": {"engine": {}}}, io.StringIO())

    def test_matrix(self):
        cases = list(matrix())
        self.assertEqual(len(cases), len({c.name for c in cases}))
        for case in cases:
            self.assertTrue(case.candidates and case.rivals)
            self.assertEqual(len(set(case.order(0))), len(case.order(0)))
            for fork in range(0, 8, 2):
                self.assertEqual(case.order(fork), case.order(fork + 1)[::-1])
            self.assertNotIn("simdjson-generic-validate", case.candidates)
            if case.name == "ndjson":
                self.assertEqual(case.rivals, ("gson-stream-lines",))
            elif case.suite == "json":
                self.assertNotIn("gson-stream-lines", case.rivals)
            if case.args[-1:] == ("heap",):
                self.assertNotIn("slab-session", case.candidates)

    def test_protobuf_confirmation_preserves_work_and_all_controls(self):
        cases = list(matrix())
        full = [c for c in cases if c.suite == "protobuf"]
        self.assertEqual(select_cases(cases), cases)
        self.assertEqual(select_cases(cases, suite="protobuf"), full)
        selected = select_cases(cases, protobuf_confirmation=True)
        self.assertEqual(len(selected), 19)
        self.assertEqual(sum(len(c.order(0)) for c in selected), 40)
        for case, original in zip(selected, full):
            reader = "generated-host"
            if original.args[-1] in ("plan-open", "decode"):
                reader = "slab" if original.args[0] == "large" else "generated-static"
            self.assertIn(reader, original.candidates)
            self.assertEqual(case, replace(original, candidates=(reader,)))
        self.assertEqual(select_cases(cases, suite="protobuf", protobuf_confirmation=True), selected)
        self.assertEqual(select_cases(cases, names=["full-plan-open"], protobuf_confirmation=True),
                         selected[:1])
        for opts in (dict(suite="json"), dict(names=["full-peak", "data-9"]),
                     dict(suite="protobuf", names=["full-peak"])):
            with self.assertRaises(ValueError):
                select_cases(cases, protobuf_confirmation=True, **opts)
        with self.assertRaises(ValueError):
            select_cases([replace(full[0], candidates=())], protobuf_confirmation=True)

    def test_mixed_text_control_uses_the_same_work(self):
        cases = {c.name: c for c in matrix()}
        original = cases["text-utf8-4096-resident"]
        varied = cases["text-varied-4096-resident"]
        self.assertNotEqual(original.args, varied.args)
        self.assertEqual(original.checksum, varied.checksum)
        self.assertEqual(original.iterations, varied.iterations)
        self.assertEqual(original.order(0), varied.order(0))

    def test_schema_getters_only_measure_protobuf_consumption(self):
        typed = {"generated-getters", "generated-host"}
        for case in matrix():
            if case.suite == "protobuf" and case.args[-1] not in ("plan-open", "decode"):
                self.assertTrue(typed.issubset(case.candidates))
                self.assertTrue({"generated-static", "generated-owned", "stock"}.issubset(case.order(0)))
            else:
                self.assertTrue(typed.isdisjoint(case.order(0)))

    def test_records(self):
        case = next(c for c in matrix() if c.name == "json-generic-ingest")
        record = dict(case=case.name, engine="jackson-tree", elapsed_ns=100, count=64, checksum=38219)
        case.validate(record, "jackson-tree", 2)
        for key, value in (("case", "ndjson"), ("engine", "gson-tree"), ("count", 2),
                           ("elapsed_ns", 0), ("checksum", 32)):
            with self.assertRaises(ValueError):
                case.validate({**record, key: value}, "jackson-tree", 2)
        data = next(c for c in matrix() if c.name == "data-9")
        data.validate(dict(case="data-9", engine="h2", elapsed_ns=100, count=1,
                           checksum=70866960387), "h2", 1)

    def test_open_measures_one_record_per_plan(self):
        cases = [c for c in matrix() if c.args[-1:] == ("plan-open",)]
        self.assertEqual({c.suite for c in cases}, {"json", "protobuf"})
        for case in cases:
            for engine in case.order(0):
                record = dict(case=case.name, engine=engine, elapsed_ns=1, count=2,
                              checksum=case.checksum)
                case.validate(record, engine, 2)
                with self.assertRaises(ValueError):
                    case.validate(dict(record, count=64), engine, 2)

    def test_counter_contract(self):
        line = "12345,,instructions:u,5812,100.00,,\n"
        log = "Events disabled\nrss-kib=123\n" + line
        self.assertEqual(counters(log), (12345, 123))
        for bad in (line, log + line, log + "rss-kib=9\n", log.replace("100.00", "85.90"),
                    log.replace("12345", "<not counted>"), log.replace("12345", "0")):
            with self.assertRaises(ValueError):
                counters(bad)

    def test_vdso_caller_is_separate_from_missing_symbols(self):
        caller = "123 clock_gettime (libc.so)"
        self.assertEqual(leaf_name(["456 [unknown] ([vdso])", caller]), "[vdso] via clock_gettime")
        self.assertEqual(leaf_name(["456 [unknown] (image)", caller]), "[unknown]")

    def test_kernel_samples_are_counted_separately_from_unresolved_user_frames(self):
        report = ("# Overhead   Samples  Command  Shared Object  Symbol\n"
                  "    60.97%       342  consumer  image      [.] decode\n"
                  "     3.16%        19  consumer  [unknown]  [k] 0000000000000000\n"
                  "     0.18%         1  JFR recorder  [unknown]  [k] scheduler\n"
                  "     0.18%         1  consumer  [unknown]  [.] 0000000000000000\n")
        self.assertEqual(kernel_samples(report), 20)
        self.assertEqual(leaf_name(["456 [unknown] ([vdso])"]), "[unknown]")

    def test_memory_breakdown(self):
        with patch.object(Path, "read_text", return_value="VmRSS: 12 kB"):
            with self.assertRaises(ValueError):
                read_memory(42)
        status = "VmRSS: 12 kB\nVmHWM: 20 kB\nRssAnon: 4 kB\nRssFile: 8 kB\nRssShmem: 0 kB\n"
        with patch.object(Path, "read_text", return_value=status):
            self.assertEqual(read_memory(42)["VmHWM"], 20)

    def test_missing_guest_frame_requires_injected_code_and_one_longer_recording(self):
        case = next(c for c in matrix() if c.name == "text-varied-4096-resident")
        with tempfile.TemporaryDirectory() as tmp, patch("fixed_profile.profile_once") as capture:
            path = Path(tmp)

            def sample(folder):
                return profile(case, "generated-host", Path("image"), 4096, path / folder, None)

            def miss(case, engine, image, iterations, directory, args):
                (directory / "jitdump").mkdir()
                (directory / "jitdump/jitted-1.so").touch()
                (directory / "perf.data").write_bytes(b"first")
                raise MissingGuestFrame()

            capture.side_effect = MissingGuestFrame()
            with self.assertRaises(MissingGuestFrame):
                sample("no-injection")
            capture.assert_called_once()
            capture.reset_mock()
            capture.side_effect = miss
            with self.assertRaises(MissingGuestFrame):
                sample("both-missed")
            self.assertEqual([call.args[3] for call in capture.call_args_list], [4096, 32768])
            self.assertEqual((path / "both-missed/missing-guest/perf.data").read_bytes(), b"first")
            capture.reset_mock()
            capture.side_effect = lambda *args: miss(*args) if args[3] == 4096 else {"guest_frames": 3}
            self.assertEqual(sample("retry"), {"guest_frames": 3, "missing_guest_iterations": 4096})

    def test_diagnostic_event_groups(self):
        case = next(c for c in matrix() if c.name == "response-106")
        events = ("cycles", "instructions", "branches", "branch-misses")
        stdout = '{"case":"response-106","engine":"batch","elapsed_ns":10,"checksum":0,"count":20}'
        stats = "".join(f"100,,{event}:u,124,100.00,,\n" for event in events)
        with tempfile.TemporaryDirectory() as folder, patch("fixed_profile.checked") as checked:
            args = (case, "image", "batch", 20, Path(folder), "perf", events)
            checked.return_value = subprocess.CompletedProcess([], 0, stdout, stats)
            self.assertEqual(run_window(*args), dict.fromkeys(events, 5.0))
            checked.return_value = subprocess.CompletedProcess([], 0, stdout, stats.replace("100.00", "50.00"))
            with self.assertRaises(ValueError):
                run_window(*args)

    def test_all_profiles_calibrate_independently_and_rss_keeps_score_counts(self):
        cases = select_cases(matrix(), protobuf_confirmation=True)
        manifest = dict(cases=[asdict(c) for c in cases], forks=4)
        records = [dict(group=c.name, case=c.name, engine=e, fork=f, checksum=c.checksum,
                        count=c.iterations * (1 if c.args[-1] == "plan-open" else 32),
                        elapsed_ns=100_000_000 if e in c.candidates else 600_000_000)
                   for c in cases for f in range(4) for e in c.order(f)]
        scored = [(c, e, c.iterations) for c in cases for e in c.order(0)]
        self.assertEqual(len(scored), 40)
        self.assertEqual(profile_plan(manifest, records, None, rss_only=True), scored)
        self.assertEqual(profile_plan(manifest, records, None),
                         [(c, e, n * (5 if e in c.candidates else 1)) for c, e, n in scored])
        grouped = profile_plan(manifest, records, ["full-peak=generated-host,stock",
                                                   "full-peak=stock-interop"])
        self.assertEqual([(e, n // c.iterations) for c, e, n in grouped],
                         [("generated-host", 5), ("stock", 5), ("stock-interop", 1)])

    def test_selected_profiles_require_unique_cells_and_complete_forks(self):
        case = next(c for c in matrix() if c.name == "full-plan-open")
        manifest = dict(cases=[asdict(case)], forks=4)
        records = [dict(group=case.name, case=case.name, engine=e, fork=f, checksum=case.checksum,
                        count=case.iterations, elapsed_ns=100_000_000)
                   for f in range(4) for e in case.order(f)]
        pick = "full-plan-open=generated-static"
        for cells in ([pick, pick], [pick + ",generated-static"], ["unknown=stock"],
                      ["full-plan-open=stock"], ["full-plan-open"]):
            with self.assertRaises(ValueError):
                profile_plan(manifest, records, cells)
        for invalid in (records[1:], records[1:] + [records[-1]], records + records[:1],
                        [dict(records[0], fork=4)] + records[1:],
                        [dict(records[0], checksum=-1)] + records[1:]):
            with self.assertRaises(ValueError):
                profile_plan(manifest, invalid, [pick])
            with self.assertRaises(ValueError):
                profile_plan(manifest, invalid, None, rss_only=True)

    def test_profile_cli_requires_one_selection_and_a_completed_score_run(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            argv = ["fixed_profile.py", "--images", folder, "--scores", folder, "--output", folder]
            for opts, smoke, complete, error in (
                    ([], False, True, "required"),
                    (["--all-cells", "--cell", "full-peak=stock"], False, True, "not allowed"),
                    (["--all-cells"], True, True, "complete scored run"),
                    (["--all-cells", "--rss-only"], False, False, "complete scored run")):
                (root / "manifest.json").write_text(json.dumps(dict(smoke=smoke)))
                if complete:
                    (root / "complete.json").write_text("{}")
                else:
                    (root / "complete.json").unlink()
                with patch("sys.argv", argv + opts), patch("sys.stderr", new_callable=io.StringIO) as err:
                    with self.assertRaises(SystemExit) as exit:
                        profile_main()
                    self.assertEqual(exit.exception.code, 2)
                    self.assertIn(error, err.getvalue())

    def test_paired_ratios_and_hardest_rival_per_metric(self):
        case = next(c for c in matrix() if c.name == "data-9")
        rounds = []
        for a, b in ((1, 2), (2, 100), (100, 1), (4, 8)):
            rounds.append(dict(frame=dict.fromkeys(METRICS, a), peek=dict.fromkeys(METRICS, b),
                               h2=dict(zip(METRICS, (4 * a, 4 * a, a)))))
        report = summarize(case, rounds)
        self.assertEqual(report["frame"]["peek"]["ns_per_item"]["td_over_rival"], 0.5)
        stream = io.StringIO()
        scoreboard({case.name: report}, stream)
        self.assertIn("ns_per_item\tpeek\t0.5", stream.getvalue())
        self.assertIn("peak_rss_kib\th2\t1.0", stream.getvalue())
