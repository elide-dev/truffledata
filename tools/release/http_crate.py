"""Stage the HTTP source download with its pinned parser and Cargo lockfile."""
import gzip
import io
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile

from maven_repo import validate_version


def stamp(text, version):
    stamped, count = re.subn(
        r'^(name = "truffledata-http"\n)version = "[0-9.]+-SNAPSHOT"$',
        rf'\g<1>version = "{version}"', text, flags=re.MULTILINE)
    if count != 1:
        raise ValueError('Expected one HTTP development version')
    return stamped.encode()


def stage(version, output):
    validate_version(version)
    repo = Path(__file__).resolve().parents[2]
    source = repo / 'http/native'
    name = f'truffledata-http-{version}'
    # cargo package strips git pins and would substitute the registry parser.
    # Preserve the exact manifest and lock in a reproducible Cargo source tree.
    files = {p: stamp((source / p).read_text(), version) for p in ('Cargo.toml', 'Cargo.lock')}
    for p in ('README.md', 'td_http.h', 'LICENSE-http-native'):
        files[p] = (source / p).read_bytes()
    for p in ('LICENSE-APACHE', 'LICENSE-MIT'):
        files[p] = (repo / p).read_bytes()
    for path in (source / 'src').rglob('*.rs'):
        files[path.relative_to(source).as_posix()] = path.read_bytes()

    with tempfile.TemporaryDirectory() as work:
        crate = Path(work) / (name + '.crate')
        with crate.open('wb') as raw, gzip.GzipFile(filename='', fileobj=raw, mode='wb', mtime=0) as gz:
            with tarfile.open(fileobj=gz, mode='w') as archive:
                for path, data in sorted(files.items()):
                    entry = tarfile.TarInfo(f'{name}/{path}')
                    entry.size = len(data)
                    archive.addfile(entry, io.BytesIO(data))
        with tarfile.open(crate) as archive:
            archive.extractall(work, filter='data')
        root = Path(work) / name
        subprocess.run(['cargo', 'test', '--locked'], cwd=root, check=True)
        subprocess.run(['cargo', 'test', '--locked', '--offline', '--no-default-features'],
                       cwd=root, check=True)
        output.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(crate, output / crate.name)


if __name__ == '__main__':
    stage(sys.argv[1], Path(sys.argv[2]))
