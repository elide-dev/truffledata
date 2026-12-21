import json
from pathlib import Path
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
