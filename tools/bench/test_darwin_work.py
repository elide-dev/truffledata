import json
from pathlib import Path
import unittest

from darwin_profile import compiled_roots, main_thread, profile_image
from darwin_work import counters, pair_engines, pair_generated, resolve, variants
from fixed_work import matrix


class DarwinWorkTest(unittest.TestCase):
    def test_http_staged_labels(self):
        cases = {c.name: c for c in matrix()}
        response = variants(cases["response-106"], True, False, False)
        self.assertEqual(response.rivals, ("batch-2", "httparse-4", "httparse-2", "httparse-8"))
        for label in response.order(0) + cases["response-106"].order(0):
            image, engine = resolve(Path("images"), "http", label)
            self.assertEqual(engine, label.split("-")[0])
            self.assertEqual(image.name, "http-" + (label.split("-")[1:] or ["4"])[0])
        self.assertEqual(variants(cases["data-9"], True, True, False), cases["data-9"])
        case = cases["data-9"]
        n = 600_000_000
        signed = int.from_bytes((case.checksum * n).to_bytes(9, "little")[:8], "little", signed=True)
        case.validate(dict(case=case.name, engine="frame", count=n, checksum=signed,
                           elapsed_ns=1000), "frame", n)

    def test_split_and_vector_support(self):
        for c in matrix():
            if c.name not in ("json-generic-ingest", "json-generic-peak"):
                continue
            case = variants(c, False, True, False)
            self.assertNotIn("simdjson-java", case.order(0))
            self.assertEqual(len(set(case.order(0))), len(case.order(0)))
            self.assertEqual(case.order(0)[::-1], case.order(1))
            for base in ("static", "runtime-plan", "interop"):
                engine = "simdjson-generic-" + base
                self.assertIn(engine if base == "interop" else engine + "-shared", case.rivals)
                self.assertIn(engine + "-split1" if base == "interop" else engine, case.candidates)
                self.assertIn(engine + "-split3", case.candidates)
            self.assertEqual(variants(c, False, False, True), c)

    def test_generated_before_and_after(self):
        for case in matrix():
            if case.suite != "protobuf":
                with self.assertRaises(ValueError):
                    pair_generated(case)
                continue
            paired = pair_generated(case)
            self.assertEqual(paired.order(0)[::-1], paired.order(1))
            self.assertEqual("stock" in paired.rivals, "stock" in case.rivals)
            for engine in paired.candidates:
                label = engine + "-before"
                self.assertIn(label, paired.rivals)
                before, name = resolve(Path("images"), case.suite, label)
                after, current = resolve(Path("images"), case.suite, engine)
                self.assertEqual((name, current), (engine, engine))
                self.assertEqual(before.name, after.name + "-before")

    def test_same_engine_pairs(self):
        for case in matrix():
            engine = case.candidates[0]
            paired = pair_engines(case, [engine])
            self.assertEqual(paired.rivals, (engine + "-before",) + case.rivals)
            image, name = resolve(Path("images"), case.suite, engine)
            before, old = resolve(Path("images"), case.suite, paired.rivals[0])
            self.assertEqual(old, name)
            self.assertEqual(before.name, image.name + "-before")
            self.assertEqual(profile_image(before, case.suite).name,
                             profile_image(image, case.suite).name + "-before")
            for invalid in ([], ["unavailable"], [engine, engine]):
                with self.assertRaises(ValueError):
                    pair_engines(case, invalid)

    def test_counters(self):
        data = dict(instructions=500, cycles=123, peak_rss_kib=10, rss_before_kib=8, rss_after_kib=9,
                    footprint_before_kib=5, footprint_after_kib=6)
        good = "td-counters=" + json.dumps(data) + "\n"
        self.assertEqual(counters(good), data)
        for rejected in ("", good * 2, good.replace("500", "0"), good.replace("10", "true")):
            with self.assertRaises(ValueError):
                counters(rejected)

    def test_sample(self):
        report = ("Process: main [12]\n    701 Thread_12 DispatchQueue_1: com.apple.main-thread  (serial)\n"
                  "    + 701 start  (in dyld) + 1\n"
                  "    +   600 bench  (in probe) + 2\n"
                  "    +   ! 20 ???  (in probe) + 3\n"
                  "    +   101 bar  (in probe) + 4\n")
        data = main_thread(report, 12)
        self.assertEqual(data["samples"], 701)
        self.assertEqual(data["unknown_leaves"], 20)
        self.assertEqual(data["top_leaves"][0], ("bench", 580))
        for text in (report.replace("bench", "FixedWork_command_0"), report.replace("[12]", "[22]")):
            with self.assertRaises(ValueError):
                main_thread(text, 12)

    def test_compiled_sample_only_inside_trace(self):
        roots = compiled_roots("[engine] opt done   engine=1  id=0     Root  |Tier 2|Time 19ms"
                               "|CodeSize   1024|Addr 0x00007000010000|CompId 1440")
        report = ("Process: main [12]\n    701 Thread_12 DispatchQueue_1: com.apple.main-thread  (serial)\n"
                  "    + 701 start  (in dyld) + 1\n"
                  "    +   600 ???  (in <unknown binary>)  [0x70000103ff]\n"
                  "    +   101 ???  (in <unknown binary>)  [0x7000010400]\n")
        data = main_thread(report, 12, roots)
        self.assertEqual(data["unknown_leaves"], 101)
        self.assertEqual(data["jit_leaves"], 600)


if __name__ == "__main__":
    unittest.main()
