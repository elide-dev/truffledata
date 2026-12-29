"""Run with python3 tools/bench/test_darwin_counters.py on an Apple silicon Mac."""

import json
import os
from pathlib import Path
import platform
import subprocess
import tempfile
import unittest


PROBE = r"""
#include <assert.h>
#include <fcntl.h>
#include <string.h>
#include <unistd.h>

static void gate(const char *command) {
  int ctl = open("ctl", O_WRONLY);
  int ack = open("ack", O_RDONLY);
  char reply[4];
  assert(write(ctl, command, strlen(command)) == (ssize_t)strlen(command));
  assert(read(ack, reply, sizeof(reply)) == 4 && !memcmp(reply, "ack\n", 4));
  close(ack);
  close(ctl);
}

static void run(long count) {
  __asm__ volatile("1: subs %0, %0, #1\n b.ne 1b" : "+r"(count) :: "cc");
}

static volatile char data[8 << 20];

int main(int argc, char **argv) {
  assert(argc == 2);
  int padded = !strcmp(argv[1], "padded");
  if (padded) run(500000000);
  gate(!strcmp(argv[1], "invalid") ? "disable\n" : "enable\n");
  run(100000000);
  for (size_t i = 0; i < sizeof(data); i += 4096) data[i] = 1;
  gate("disable\n");
  if (padded) run(500000000);
  return !strcmp(argv[1], "failure");
}
"""


@unittest.skipUnless(platform.system() == "Darwin" and platform.machine() == "arm64", "Apple silicon")
class DarwinCountersTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.folder = Path(tmp.name)
        for name in ("ctl", "ack"):
            os.mkfifo(cls.folder / name)
        helper = Path(__file__).with_name("darwin_counters.c").resolve()
        compiler = ["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", "-O2"]
        subprocess.run([*compiler, helper, "-o", "helper"], cwd=cls.folder, check=True)
        subprocess.run([*compiler, "-x", "c", "-", "-o", "probe"], cwd=cls.folder,
                       check=True, text=True, input=PROBE)

    def launch(self, *args):
        return subprocess.run(["./helper", "--", *args], cwd=self.folder,
                              env=dict(os.environ, TD_PERF_DIR=str(self.folder)),
                              capture_output=True, text=True, timeout=10)

    def test_window(self):
        # Two instructions per iteration. The padded run also executes two billion
        # outside the window. Leave room for page faults, kernel work and gates.
        for mode in ("plain", "padded"):
            with self.subTest(mode=mode):
                result = self.launch("./probe", mode)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertTrue(result.stderr.startswith("td-counters="))
                counters = json.loads(result.stderr.split("=", 1)[1])
                self.assertAlmostEqual(counters["instructions"], 200_000_000, delta=10_000_000)
                self.assertGreater(counters["cycles"], 0)
                for key in ("rss", "footprint"):
                    before, after = counters[key + "_before_kib"], counters[key + "_after_kib"]
                    self.assertGreater(before, 0)
                    self.assertGreater(after - before, 7 * 1024)
                self.assertGreaterEqual(counters["peak_rss_kib"], counters["rss_after_kib"])

    def test_rejects_incomplete_or_invalid_runs(self):
        for child in (("/usr/bin/true",), ("./probe", "invalid"), ("./probe", "failure")):
            with self.subTest(child=child):
                result = self.launch(*child)
                self.assertNotEqual(result.returncode, 0)
                self.assertNotIn("td-counters=", result.stderr)


if __name__ == "__main__":
    unittest.main()
