"""Integrity checks for the Arrow comparison driver. No wall-clock thresholds."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import pair


class PairTest(unittest.TestCase):
    def test_peak_units_and_missing_observations(self):
        self.assertEqual(pair.peak_bytes('Linux', 'warning\nrss-kib=2123\n'), 2123 * 1024)
        self.assertEqual(pair.peak_bytes('Darwin', '  2123  maximum resident set size\n'), 2123)
        for stderr in ('', 'rss-kib=0', 'rss-kib=100\nrss-kib=100'):
            with self.assertRaises(ValueError):
                pair.peak_bytes('Linux', stderr)

    def test_pair_ratios_use_matching_forks(self):
        def row(value):
            return dict(ns_per_stream=value, ns_per_row=value, peak_rss_bytes=value,
                        heap_bytes_per_row=0)
        results = pair.summarize([dict(td=row(20), stock=row(10)),
                                  dict(td=row(100), stock=row(100)),
                                  dict(td=row(10), stock=row(20))])
        self.assertEqual(results['ns_per_row']['median_td_over_stock'], 1)
        self.assertEqual(results['ns_per_row']['ratio_range'], [0.5, 2])
        self.assertNotIn('median_td_over_stock', results['heap_bytes_per_row'])

    def test_bad_windows_and_incomplete_stream_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / 'input'
            source.write_bytes(pair.EOS)
            out = Path(directory) / 'output'
            record = dict(engine='td', stage='encode', rows=16, input_bytes=8,
                          output_bytes=8, iterations=2, checksum=4, elapsed_ns=[5] * 5,
                          heap_bytes=[0] * 5)

            def measure(data, **changes):
                def invoke(*args, **kwargs):
                    out.write_bytes(data)
                    return json.dumps(dict(record, **changes)), 4096
                with patch.object(pair, 'run', invoke):
                    return pair.observe({'td': 'td'}, 'td', 'encode', 16, source, out, 2)

            self.assertEqual(measure(pair.EOS)['ns_per_stream'], 2.5)
            with self.assertRaises(ValueError):
                measure(bytes(8))
            for key, value in [('rows', 15), ('iterations', 3), ('elapsed_ns', [0] * 5),
                               ('heap_bytes', []), ('output_bytes', 7)]:
                with self.subTest(key=key), self.assertRaises(ValueError):
                    measure(pair.EOS, **{key: value})

    def test_different_cross_read_is_rejected(self):
        def observe(images, engine, stage, rows, source, out, validation):
            if stage == 'encode':
                return dict(output_sha256='a' * 64)
            return dict(checksum=1 if engine == 'stock' and source == out else 0)

        with patch.object(pair, 'observe', observe), self.assertRaises(ValueError):
            pair.check({'td': 'td', 'stock': 'stock'}, 16, 'source', 'out')


if __name__ == '__main__':
    unittest.main()
