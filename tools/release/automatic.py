"""Prepare the shared signing input and verify both public distributions."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import time
import xml.etree.ElementTree as ET

from central import checked_payloads
from maven_repo import MODULES, TRIPLES, checksums, native_suffixes, update_metadata
from maven_signing import install, payload_names

BUCKET = 'maven:elide-maven/'
PUBLIC = 'https://maven.elide.dev/'


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def entry(path):
    return f'{digest(path)}  {path.name}\n'


def prepare(repo, version, revision, output):
    files = checked_payloads(repo, version)
    if {p.relative_to(repo).as_posix() for p in files} != payload_names(version):
        raise ValueError('Unexpected Maven inventory')
    downloads = output / 'downloads'
    downloads.mkdir(parents=True)
    manifest = {}
    for path in files:
        relative = path.relative_to(repo)
        target = output / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, target)
        suffix = path.name.removeprefix(f'{relative.parts[2]}-{version}')
        if suffix in native_suffixes() + ('-native.h',) or suffix in {f'-{c}.json' for c in TRIPLES}:
            manifest[path.name] = ('native', f'maven:{relative}', path)
    for triple in TRIPLES.values():
        name = f'truffledata-csv-native-{version}-{triple}.tar.zst'
        manifest[name] = ('sdk-bundle', f'staging:bundles/{name}', Path(str(repo) + '.bundles') / name)
    for module in ('grpc', 'http'):
        name = f'truffledata-{module}-{version}.crate'
        manifest[name] = ('cargo', f'staging:bundles/{name}', Path(str(repo) + '.bundles') / name)
    inventory = {}
    for name, (kind, source, path) in manifest.items():
        shutil.copyfile(path, downloads / name)
        inventory[name] = dict(kind=kind, source=source, bytes=path.stat().st_size, sha256=digest(path))
    (downloads / 'release-assets.json').write_text(json.dumps(dict(
        revision=revision, tag='v' + version, copied_files=len(inventory), files=inventory),
        indent=2, sort_keys=True) + '\n')
    for path in list(downloads.iterdir()):
        (downloads / (path.name + '.sha256')).write_text(entry(path))
    (downloads / 'SHA256SUMS').write_text(''.join(map(entry, sorted(downloads.iterdir()))))


def preflight(module, version, metadata):
    name = 'truffledata-' + module
    prefix = 'dev/elide/' + name + '/'
    remote = BUCKET + prefix
    versions = subprocess.check_output(['rclone', 'lsf', remote, '--dirs-only'], text=True).splitlines()
    if version + '/' in versions:
        raise ValueError('Immutable version already exists: ' + prefix + version)
    path = metadata / prefix / 'maven-metadata.xml'
    path.parent.mkdir(parents=True, exist_ok=True)
    if versions:
        data = subprocess.check_output(['rclone', 'cat', remote + path.name])
        current = ET.fromstring(data).findtext('versioning/release', '')
        if not re.fullmatch(r'\d+\.\d+\.\d+', current) or tuple(map(int, current.split('.'))) >= tuple(map(int, version.split('.'))):
            raise ValueError('Unexpected release metadata: ' + prefix + current)
        path.write_bytes(data)
    update_metadata(path, name, version)


def assemble(version):
    # Reconstruct checksum sidecars from the exact payloads the signer received.
    for name in sorted(payload_names(version)):
        path = Path('payloads') / name
        path.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(Path('assets') / name, path)
        checksums(path)
        signature = Path('signed/signatures') / (name + '.asc')
        target = Path('maven/signatures') / (name + '.asc')
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(signature, target)
    shutil.copyfile('signed/release-key.asc', 'maven/release-key.asc')
    install(Path('payloads'), Path('maven'), version)
    with ThreadPoolExecutor(6) as workers:
        list(workers.map(lambda module: preflight(module, version, Path('metadata')), MODULES))


def verify(directory):
    def check(path):
        url = PUBLIC + path.relative_to(directory).as_posix()
        for attempt in range(6):
            target = url if not attempt else f'{url}?verify={time.time_ns()}'
            result = subprocess.run(['curl', '-fsSL', '--max-time', '60', target], capture_output=True)
            if result.returncode == 0 and result.stdout == path.read_bytes():
                return
            time.sleep(2 ** attempt)
        raise ValueError('Public bytes differ: ' + url)

    files = [p for p in directory.rglob('*') if p.is_file()]
    if not files:
        raise ValueError('Empty distribution')
    with ThreadPoolExecutor(10) as workers:
        list(workers.map(check, files))
    print(f'Verified {len(files)} public files')


def github(*args):
    return subprocess.check_output(['gh', *args], text=True).strip()


def check_revision(revision, main):
    if not re.fullmatch(r'[0-9a-f]{40}', revision):
        raise ValueError('Expected a full release commit')
    subprocess.run(['git', 'merge-base', '--is-ancestor', revision, main], check=True)


def guard(tag, revision):
    if not re.fullmatch(r'v\d+\.\d+\.\d+', tag):
        raise ValueError('Expected stable release tag')
    repo = 'repos/' + os.environ['GITHUB_REPOSITORY']
    ref = json.loads(github('api', f'{repo}/git/ref/tags/{tag}'))['object']
    if ref['type'] != 'tag':
        raise ValueError('Expected annotated tag')
    signed = json.loads(github('api', f'{repo}/git/tags/{ref["sha"]}'))
    if (signed['tag'] != tag or not signed['verification']['verified']
            or signed['tagger']['email'] != 'elidebot@elide.dev'
            or signed['object']['type'] != 'commit' or signed['object']['sha'] != revision):
        raise ValueError('Release signer or tested commit mismatch')
    release = json.loads(github('release', 'view', tag, '--json', 'tagName,isDraft,databaseId'))
    if release['tagName'] != tag:
        raise ValueError('Wrong release')
    if not release['isDraft']:
        names = github('api', '--paginate', f'{repo}/releases/{release["databaseId"]}/assets?per_page=100',
                       '--jq', '.[].name').splitlines()
        sums = github('release', 'download', tag, '-p', 'SHA256SUMS', '-O', '-')
        originals = {line.split('  ', 1)[1] for line in sums.splitlines()} | {'SHA256SUMS'}
        expected = {name + suffix for name in originals for suffix in ('', '.asc', '.sigstore.json')}
        if set(names) != expected | {'release-key.asc'} or 'release-assets.json' not in originals:
            raise ValueError('Incomplete published release')
        print('Release already published, leaving tag and assets untouched')
    return release['isDraft']


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('operation', choices=['guard', 'prepare', 'assemble', 'payloads', 'metadata'])
    args = parser.parse_args()
    tag = os.environ['TAG']
    sha = os.environ['RELEASE_SHA']
    if args.operation == 'guard':
        check_revision(sha, os.environ['GITHUB_SHA'])
        draft = guard(tag, sha)
        with open(os.environ['GITHUB_OUTPUT'], 'a') as output:
            print(f'draft={str(draft).lower()}', file=output)
    elif args.operation == 'prepare':
        prepare(Path(os.environ['REPO']), tag[1:], sha, Path('assets'))
    elif args.operation == 'assemble':
        if not guard(tag, sha):
            raise ValueError('Draft already published')
        assemble(tag[1:])
    else:
        verify(Path(args.operation))
