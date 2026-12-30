"""Check highlight card decisions without requiring fonts or a benchmark host."""
from dataclasses import asdict, replace
import gzip
import json
from pathlib import Path
import tempfile
import unittest

from fixed_work import summarize
from plot_highlights import CASES, Capture, badge, cards, validate


class HighlightTest(unittest.TestCase):
    def setUp(self):
        self.reader = 'simdjson-generic-projected'
        case = replace(CASES['json-generic-peak'], iterations=1, candidates=(self.reader,),
                       rivals=(self.reader + '-before', 'gson-tree', 'jackson-tree'))
        self.manifest = dict(revision='rev', cases=[asdict(case)], smoke=False, forks=4)
        # The old image is faster than either external reader. Jackson wins on
        # median time and Gson on memory. All three panels must show Jackson.
        times = {self.reader: [10, 10, 20, 20], self.reader + '-before': [1] * 4,
                 'gson-tree': [30] * 4, 'jackson-tree': [20, 20, 20, 80]}
        rounds = []
        for fork in range(4):
            row = {}
            for engine in case.order(fork):
                ns = times[engine][fork]
                row[engine] = dict(
                    suite=case.suite, group=case.name, case=case.name, engine=engine, fork=fork,
                    checksum=case.checksum, count=32, elapsed_ns=32 * ns, ns_per_item=ns,
                    instructions=320, instructions_per_item=10,
                    peak_rss_kib={'gson-tree': 1024, 'jackson-tree': 2048}.get(engine, 3072))
            rounds.append(row)
        self.summary = {case.name: summarize(case, rounds)}
        self.samples = [record for row in rounds for record in row.values()]

    def test_retained_readers_stay_in_separate_rows(self):
        from unittest.mock import Mock
        pb, http, js = (Mock() for _ in range(3))
        for c in (pb, http, js):
            c.panels.side_effect = lambda group, title, engine, *_: [(group, engine)] * 3
        host = self.reader + '-host'
        js.summary = {'json-generic-peak': {host: {}, self.reader: {}}}
        list(cards(pb, http, js))
        self.assertEqual([(call.args[0], call.args[2]) for call in js.panels.call_args_list[:3]], [
            ('json-generic-ingest', self.reader), ('json-generic-peak', host),
            ('json-generic-peak', self.reader)])
        self.assertEqual(pb.panels.call_args_list[0].args[0], 'text-ascii-4096-resident')

    def test_one_control_and_paired_ratios(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)
            (path / 'manifest.json').write_text(json.dumps(self.manifest))
            (path / 'complete.json').write_text('{}')
            with gzip.open(path / 'samples.jsonl.gz', 'wt') as stream:
                stream.writelines(json.dumps(s) + '\n' for s in self.samples)
            with gzip.open(path / 'summary.json.gz', 'wt') as stream:
                json.dump(self.summary, stream)
            capture = Capture(path)
        panels = capture.panels('json-generic-peak', 'Reads', self.reader, 'TD', 'document')
        self.assertEqual([p.rows[1].label for p in panels], ['Jackson tree'] * 3)
        self.assertEqual([r.value for r in panels[0].rows], [15, 20])
        self.assertEqual(panels[0].chip, ('2.00× faster', 'neutral'))
        self.assertEqual(panels[1].chip, ('0.0% difference', 'neutral'))
        self.assertEqual([r.value for r in panels[2].rows], [3, 2])
        self.assertEqual(panels[2].chip, ('50.0% higher peak RSS', 'bad'))

    def test_time_loss_is_reported(self):
        score = dict(td_over_rival=1.25, paired_range=[1.1, 1.3])
        self.assertEqual(badge('ns_per_item', score), ('1.25× slower', 'bad'))

    def test_rejects_missing_duplicate_and_invalid_records(self):
        for records in (self.samples[:-1], self.samples + self.samples[:1],
                        [self.samples[1]] + self.samples[1:]):
            with self.assertRaises(ValueError):
                validate(self.manifest, records, self.summary)
        for key in ('checksum', 'count', 'ns_per_item', 'instructions', 'peak_rss_kib'):
            with self.subTest(key=key), self.assertRaises(ValueError):
                records = [dict(self.samples[0], **{key: 0})] + self.samples[1:]
                validate(self.manifest, records, self.summary)

    def test_rejects_stale_summary(self):
        self.summary['json-generic-peak'][self.reader]['jackson-tree']['ns_per_item']['td'] = 20
        with self.assertRaisesRegex(ValueError, 'Summary disagrees'):
            validate(self.manifest, self.samples, self.summary)
