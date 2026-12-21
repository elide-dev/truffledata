"""Exercise the release lock job without using GitHub credentials or a live branch."""
import base64
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import refresh_release_lock as job


class ReleaseLockTest(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.module = Path(scratch.name) / 'MODULE.bazel'
        self.lock = Path(scratch.name) / 'MODULE.bazel.lock'
        self.original = b'module(\n    version = "1.2.3",  # x-release-please-version\n)\n'
        self.candidate = self.original.replace(b'1.2.3', b'1.2.4')
        self.before = b'{"moduleExtensions":{"gvm":{"general":{"usagesDigest":"old"}}}}'
        self.after = self.before.replace(b'old', b'new')
        self.module.write_bytes(self.original)
        self.lock.write_bytes(self.before)
        self.enterContext(patch.multiple(job, MODULE=self.module, LOCK=self.lock))
        self.git = self.enterContext(patch.object(job, 'git'))
        self.run = self.enterContext(patch.object(job.subprocess, 'run'))
        self.run.side_effect = self.bazel

    def bazel(self, cmd, **kwargs):
        self.assertEqual(self.module.read_bytes(), self.candidate)
        if '--lockfile_mode=update' in cmd:
            self.lock.write_bytes(self.after)
        else:
            self.assertIn('--lockfile_mode=error', cmd)

    def test_refresh_and_repeat(self):
        self.git.side_effect = [self.candidate, self.before, self.candidate, self.after]
        self.assertEqual(job.refresh('head'), self.after)
        self.assertIsNone(job.refresh('head'))
        self.assertEqual(self.run.call_count, 4)
        self.assertEqual(self.module.read_bytes(), self.original)
        self.assertEqual(self.lock.read_bytes(), self.before)

    def test_unexpected_module_change_is_never_run(self):
        self.git.return_value = self.candidate + b'other_rule()\n'
        with self.assertRaises(ValueError):
            job.refresh('head')
        self.run.assert_not_called()

    def test_conflicting_lock_edits(self):
        self.git.side_effect = [self.candidate, b'other']
        with self.assertRaises(ValueError):
            job.refresh('head')

    def test_reject_dependency_drift(self):
        self.git.side_effect = [self.candidate, self.before]
        self.after = b'{"moduleExtensions":{}}'
        with self.assertRaises(ValueError):
            job.refresh('head')

    def test_restore_on_error(self):
        self.git.side_effect = [self.candidate, self.before]
        self.run.side_effect = [None, subprocess.CalledProcessError(1, 'bazel')]
        with self.assertRaises(subprocess.CalledProcessError):
            job.refresh('head')
        self.assertEqual(self.module.read_bytes(), self.original)
        self.assertEqual(self.lock.read_bytes(), self.before)

    def test_commit_only_lock_at_expected_head(self):
        release = {'baseBranchName': 'main', 'headBranchName': job.BRANCH}
        self.git.side_effect = [b'', b'head\n']
        self.run.side_effect = None
        with patch.dict(job.os.environ, RELEASE_PRS=json.dumps([release]), GITHUB_REPOSITORY='owner/repo'), \
                patch.object(job, 'refresh', return_value=self.after):
            job.main()
        commit = json.loads(self.run.call_args.kwargs['input'])['variables']['input']
        self.assertEqual(commit['expectedHeadOid'], 'head')
        self.assertEqual(commit['branch']['branchName'], job.BRANCH)
        self.assertEqual(commit['fileChanges'], {'additions': [
            {'path': str(self.lock), 'contents': base64.b64encode(self.after).decode('ascii')}]})
