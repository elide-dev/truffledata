import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'tools/release'))
import automatic


class PublicationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.meta = Path(self.temp.name)

    @patch('automatic.checked_payloads', return_value=[])
    @patch('automatic.payload_names', return_value=set())
    @patch('automatic.TRIPLES', {})
    def test_rust_crates_enter_signed_download_inventory(self, names, payloads):
        bundles = self.meta / 'repo.bundles'
        bundles.mkdir()
        names = ['truffledata-grpc-1.2.3.crate', 'truffledata-http-1.2.3.crate']
        for name in names:
            (bundles / name).write_bytes(name.encode())
        output = self.meta / 'assets'
        automatic.prepare(self.meta / 'repo', '1.2.3', 'a' * 40, output)
        downloads = output / 'downloads'
        for name in names:
            record = json.loads((downloads / 'release-assets.json').read_text())['files'][name]
            self.assertEqual(record['kind'], 'cargo')
            self.assertEqual(record['sha256'], automatic.digest(bundles / name))
            self.assertIn(automatic.entry(downloads / name), (downloads / 'SHA256SUMS').read_text())

    @patch('automatic.subprocess.run')
    def test_release_must_be_a_full_commit_on_main(self, run):
        tested, newer = '1' * 40, '2' * 40
        for bad in ('main', 'v0.32.0', '--help', tested[:12], tested + '\n'):
            with self.assertRaises(ValueError):
                automatic.check_revision(bad, newer)
        run.assert_not_called()
        automatic.check_revision(tested, newer)
        run.assert_called_once_with(['git', 'merge-base', '--is-ancestor', tested, newer], check=True)
        run.side_effect = subprocess.CalledProcessError(1, 'git')
        with self.assertRaises(subprocess.CalledProcessError):
            automatic.check_revision(newer, tested)

    @patch('automatic.subprocess.check_output')
    def test_existing_version_stops_before_upload(self, output):
        output.return_value = '0.28.2/\n'
        with self.assertRaisesRegex(ValueError, 'Immutable'):
            automatic.preflight('core', '0.28.2', self.meta)
        output.assert_called_once()

    @patch('automatic.subprocess.check_output')
    def test_preserve_history(self, output):
        output.side_effect = ['0.28.1/\n', b'''<metadata><groupId>dev.elide</groupId>
          <artifactId>truffledata-core</artifactId><versioning><release>0.28.1</release>
          <versions><version>0.28.1</version></versions></versioning></metadata>''']
        automatic.preflight('core', '0.28.2', self.meta)
        data = (self.meta / 'dev/elide/truffledata-core/maven-metadata.xml').read_text()
        self.assertIn('<version>0.28.1</version>', data)
        self.assertIn('<release>0.28.2</release>', data)

    @patch.dict('os.environ', GITHUB_REPOSITORY='elide-dev/truffledata')
    @patch('automatic.github')
    def test_tag_must_match_tested_commit(self, github):
        github.side_effect = [json.dumps(dict(object=dict(type='tag', sha='object'))),
                              json.dumps(dict(tag='v1.0.0', verification=dict(verified=True),
                                              tagger=dict(email='elidebot@elide.dev'),
                                              object=dict(type='commit', sha='different')))]
        with self.assertRaisesRegex(ValueError, 'tested commit'):
            automatic.guard('v1.0.0', 'expected')

    @patch.dict('os.environ', GITHUB_REPOSITORY='elide-dev/truffledata')
    @patch('automatic.github')
    def test_published_release_is_read_only(self, github):
        assets = ['release-key.asc'] + [name + suffix for name in ('SHA256SUMS', 'release-assets.json')
                                       for suffix in ('', '.asc', '.sigstore.json')]
        github.side_effect = [json.dumps(dict(object=dict(type='tag', sha='object'))),
                              json.dumps(dict(tag='v1.0.0', verification=dict(verified=True),
                                              tagger=dict(email='elidebot@elide.dev'),
                                              object=dict(type='commit', sha='tested'))),
                              json.dumps(dict(tagName='v1.0.0', isDraft=False, databaseId=1)),
                              '\n'.join(assets), '0' * 64 + '  release-assets.json']
        self.assertFalse(automatic.guard('v1.0.0', 'tested'))
        for call in github.call_args_list:
            self.assertIn(call.args[0], ('api', 'release'))
            self.assertFalse({'--method', 'upload', 'edit', 'delete'} & set(call.args))
