#!/usr/bin/env python3
"""Exchange qualified Maven payloads with the shared OpenPGP signing workflow."""
import argparse
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile

from central import checked_payloads
from maven_repo import MODULES, MUSL_MODULES, TRIPLES, artifact_suffixes, native_suffixes, validate_version


ASSET_KEY = '12B8007E85461C7EA428671B0FE294584DFBBB97'


def payload_names(version):
    validate_version(version)
    names = set()
    for module in MODULES:
        artifact = 'truffledata-' + module
        prefix = f'dev/elide/{artifact}/{version}/{artifact}-{version}'
        names.update(prefix + suffix for suffix in artifact_suffixes(module))
        if module == 'csv-native':
            names.update(f'{prefix}-{classifier}.json' for classifier in TRIPLES)
        if module in MUSL_MODULES:
            for classifier, triple in TRIPLES.items():
                for suffix in native_suffixes((classifier,)):
                    names.add(prefix + suffix.replace(classifier, triple, 1))
    return names


def pack(repository, archive, version):
    files = checked_payloads(repository, version)
    if {p.relative_to(repository).as_posix() for p in files} != payload_names(version):
        raise ValueError('Staged Maven payload inventory differs from the release layout')
    with zipfile.ZipFile(archive, 'x', compression=zipfile.ZIP_DEFLATED) as bundle:
        for path in files:
            bundle.write(path, path.relative_to(repository))


def unpack(directory, archive, version):
    expected = payload_names(version)
    with zipfile.ZipFile(archive) as bundle:
        names = bundle.namelist()
        if len(names) != len(expected) or set(names) != expected:
            raise ValueError('Maven signing input differs from the release layout')
        directory.mkdir(parents=True, exist_ok=False)
        for name in sorted(expected):
            path = directory / name
            path.parent.mkdir(parents=True, exist_ok=True)
            with bundle.open(name) as source, path.open('xb') as output:
                shutil.copyfileobj(source, output)


def install(repository, signed, version):
    files = checked_payloads(repository, version)
    expected = {p.relative_to(repository).as_posix() for p in files}
    signatures = signed / 'signatures'
    sidecars = {p.relative_to(signatures).as_posix() for p in signatures.rglob('*') if p.is_file()}
    if expected != payload_names(version) or sidecars != {name + '.asc' for name in expected}:
        raise ValueError('Maven signature inventory differs from the qualified payloads')
    with tempfile.TemporaryDirectory() as keyring:
        gpg = ['gpg', '--batch', '--no-options', '--homedir', keyring]
        subprocess.run([*gpg, '--import', signed / 'release-key.asc'], check=True)
        for path in files:
            sidecar = signatures / (path.relative_to(repository).as_posix() + '.asc')
            result = subprocess.run([*gpg, '--status-fd=1', '--verify', sidecar, path],
                                    check=True, capture_output=True, text=True)
            valid = [line.split() for line in result.stdout.splitlines()
                     if line.startswith('[GNUPG:] VALIDSIG ')]
            if len(valid) != 1 or valid[0][-1] != ASSET_KEY:
                raise ValueError('Unexpected release signer for ' + str(path))
    for path in files:
        shutil.copyfile(signatures / (path.relative_to(repository).as_posix() + '.asc'), str(path) + '.asc')
    print(f'Installed {len(files)} verified OpenPGP signatures')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    operations = parser.add_subparsers(dest='operation', required=True)
    for name in ('pack', 'unpack', 'install'):
        operation = operations.add_parser(name)
        operation.add_argument('directory', type=Path)
        operation.add_argument('signatures' if name == 'install' else 'archive', type=Path)
        operation.add_argument('version')
    args = parser.parse_args()
    if args.operation == 'install':
        install(args.directory, args.signatures, args.version)
    else:
        (pack if args.operation == 'pack' else unpack)(args.directory, args.archive, args.version)
