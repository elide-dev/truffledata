"""Refresh the release PR's Bazel lock from a trusted main checkout."""
import base64
import json
import os
from pathlib import Path
import re
import subprocess

BRANCH = 'release-please--branches--main--components--truffledata'
MODULE = Path('MODULE.bazel')
LOCK = Path('MODULE.bazel.lock')
VERSION = re.compile(rb'(?m)^    version = "[0-9]+\.[0-9]+\.[0-9]+",  # x-release-please-version$')
QUERY = ['bazel', 'query', '--config=local', '@graalvm_linux_amd64_toolchains//:all']
COMMIT = """
mutation($input: CreateCommitOnBranchInput!) {
  createCommitOnBranch(input: $input) { commit { url } }
}
"""


def git(*args):
    return subprocess.check_output(['git', *args])


# A release version can affect usage digests, never the pinned dependency data.
def without_digest(data):
    lock = json.loads(data)
    for variants in lock['moduleExtensions'].values():
        for entry in variants.values():
            entry.pop('usagesDigest', None)
    return lock


def refresh(head):
    # Never check out or execute release-branch build files with write permissions.
    original = MODULE.read_bytes()
    candidate = git('show', f'{head}:{MODULE}')
    version = VERSION.findall(candidate)
    if len(version) != 1 or VERSION.sub(version[0], original) != candidate:
        raise ValueError('Expected only a release version change in MODULE.bazel')

    current = git('show', f'{head}:{LOCK}')
    baseline = LOCK.read_bytes()
    try:
        MODULE.write_bytes(candidate)
        # Evaluating the toolchain extension updates usagesDigest without fetching an SDK.
        subprocess.run([*QUERY, '--lockfile_mode=update'], check=True)
        subprocess.run([*QUERY, '--lockfile_mode=error'], check=True)
        updated = LOCK.read_bytes()
    finally:
        MODULE.write_bytes(original)
        LOCK.write_bytes(baseline)
    if current == updated:
        return None
    if current != baseline:
        raise ValueError('Release PR already has different lockfile edits')
    if without_digest(updated) != without_digest(baseline):
        raise ValueError('Unexpected dependency changes during release lock refresh')
    return updated


def main():
    prs = json.loads(os.environ['RELEASE_PRS'])
    if not any(pr['headBranchName'] == BRANCH and pr['baseBranchName'] == 'main' for pr in prs):
        return
    git('fetch', '--no-tags', '--depth=1', 'origin', f'refs/heads/{BRANCH}')
    head = git('rev-parse', 'FETCH_HEAD').decode().strip()
    updated = refresh(head)
    if updated is None:
        print('Release lockfile already current')
        return
    # Atomically reject a concurrent release-please update. Only the lockfile is written.
    commit = {
        'branch': {'repositoryNameWithOwner': os.environ['GITHUB_REPOSITORY'], 'branchName': BRANCH},
        'expectedHeadOid': head,
        'message': {'headline': 'build: refresh Bazel lock for release version'},
        'fileChanges': {'additions': [
            {'path': str(LOCK), 'contents': base64.b64encode(updated).decode('ascii')},
        ]},
    }
    subprocess.run(['gh', 'api', 'graphql', '--input', '-'], check=True, text=True,
                   input=json.dumps({'query': COMMIT, 'variables': {'input': commit}}))


if __name__ == '__main__':
    main()
