import io
import subprocess
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path
from unittest.mock import patch

from fixed_profile import leaf_name, read_memory, run_window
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
        self.assertEqual(leaf_name(["456 [unknown] ([vdso])"]), "[unknown]")

    def test_memory_breakdown(self):
        with patch.object(Path, "read_text", return_value="VmRSS: 12 kB"):
            with self.assertRaises(ValueError):
                read_memory(42)
        status = "VmRSS: 12 kB\nVmHWM: 20 kB\nRssAnon: 4 kB\nRssFile: 8 kB\nRssShmem: 0 kB\n"
        with patch.object(Path, "read_text", return_value=status):
            self.assertEqual(read_memory(42)["VmHWM"], 20)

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
