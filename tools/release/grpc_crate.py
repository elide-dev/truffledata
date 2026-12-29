"""Stage a versioned Cargo download from the same checkout as the Maven payloads."""
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

from maven_repo import validate_version


def stage(version, output):
    validate_version(version)
    source = Path(__file__).resolve().parents[2] / 'grpc/native'
    with tempfile.TemporaryDirectory() as work:
        root = Path(work)
        shutil.copytree(source / 'src', root / 'src')
        shutil.copyfile(source / 'README.md', root / 'README.md')
        manifest = (source / 'Cargo.toml').read_text()
        stamped, count = re.subn(r'^version = "[0-9.]+-SNAPSHOT"$', f'version = "{version}"',
                                 manifest, flags=re.MULTILINE)
        if count != 1:
            raise ValueError('Expected one gRPC development version')
        (root / 'Cargo.toml').write_text(stamped)
        # The crate has no external dependencies. Verify the actual archive in isolation.
        subprocess.run(['cargo', 'package', '--offline', '--target-dir', 'target'], cwd=root, check=True)
        name = f'truffledata-grpc-{version}'
        package = root / 'target/package'
        subprocess.run(['cargo', 'test', '--offline', '--locked'], cwd=package / name, check=True)
        output.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(package / (name + '.crate'), output / (name + '.crate'))


if __name__ == '__main__':
    stage(sys.argv[1], Path(sys.argv[2]))
