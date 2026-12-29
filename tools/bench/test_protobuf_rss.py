import argparse
from dataclasses import asdict
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from fixed_work import matrix, select_cases
from protobuf_rss import IMAGES, capture, margins, stage


class ProtobufRssTest(unittest.TestCase):
    def setUp(self):
        self.case, = select_cases(matrix(), names=["full-peak"], protobuf_confirmation=True)
        self.manifest = dict(smoke=False, forks=2, cases=[asdict(self.case)])
        self.rows = []
        for i in range(2):
            peaks = {"generated-host": 20 + i, "stock": 23, "stock-interop": 40 if i == 0 else 21}
            for engine in self.case.order(i):
                self.rows.append(dict(group=self.case.name, case=self.case.name, fork=i, engine=engine,
                                      peak_rss_kib=peaks[engine], elapsed_ns=100, checksum=self.case.checksum,
                                      count=self.case.iterations * 32))

    def test_lead_uses_the_lowest_rival_in_each_fork_and_ties_do_not_win(self):
        result, = margins(self.manifest, self.rows)
        self.assertEqual(result, ("full-peak", "generated-host", 20, 20.5, 21, 0, 1.5, 1, 2))
        for rows in [self.rows[:-1], self.rows * 2, self.rows[::-1],
                     [dict(self.rows[0], peak_rss_kib=0), *self.rows[1:]]]:
            with self.assertRaises(ValueError):
                list(margins(self.manifest, rows))

    def test_two_independent_copies_are_used_for_all_replays_and_cleaned_up(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for name in IMAGES:
                (root / name).write_bytes(name.encode())
            args = argparse.Namespace(images=root, tmpfs=root, output=root / "out", cpu=12, replicas=2,
                                      revision="source", jfr="jfr", perf="perf")
            paths = []

            def invoke(command, check):
                self.assertTrue(check)
                path = Path(command[command.index("--images") + 1])
                paths.append(path)
                self.assertTrue(all((path / name).read_bytes() == name.encode() for name in IMAGES))
                if "--protobuf-confirmation" in command and "--smoke" not in command:
                    out = command[command.index("--output") + 1]
                    out.mkdir()
                    (out / "manifest.json").write_text(json.dumps(self.manifest))
                    (out / "samples.jsonl").write_text("".join(json.dumps(r) + "\n" for r in self.rows))

            with patch("protobuf_rss.os.access", return_value=True), \
                    patch("protobuf_rss.subprocess.check_output", return_value="tmpfs\n"), \
                    patch("protobuf_rss.subprocess.run", side_effect=invoke):
                capture(args)
                a, _, b = paths[:3]
                self.assertNotEqual(a, b)
                self.assertEqual(paths, [a, a, b, b] * 2)
                self.assertFalse(a.exists() or b.exists())
                self.assertEqual(len((args.output / "rss.tsv").read_text().splitlines()), 3)
                args.output = root / "failed"
                with patch("protobuf_rss.subprocess.run", side_effect=subprocess.CalledProcessError(1, "bench")):
                    with self.assertRaises(subprocess.CalledProcessError):
                        capture(args)
                self.assertFalse(list(root.glob("td-fixed.*")))
                self.assertFalse((args.output / "rss.tsv").exists())

    def test_wrong_filesystem_or_image_is_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "images").mkdir()
            (root / IMAGES[0]).write_bytes(b"changed")
            for fs in ("ext4", "tmpfs"):
                with patch("protobuf_rss.subprocess.check_output", return_value=fs):
                    with self.assertRaises(ValueError):
                        stage(root, root / "images", {IMAGES[0]: "different"})
