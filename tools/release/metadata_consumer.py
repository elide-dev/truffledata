#!/usr/bin/env python3
"""Resolve the staged module graph and run the reader examples with the release JDK."""
import argparse
import json
import os
from pathlib import Path
import platform
import subprocess
import tempfile

from maven_repo import CLASSIFIERS, MODULES, validate_version

ROOT = Path(__file__).resolve().parents[2]
CONSUMERS = {
    'arrow': 'ArrowConsumer',
    'grpc': 'GrpcConsumer',
    'http': 'Check',
    'rkyv': 'ReaderConsumer',
    'toml': 'TomlConsumer',
}


def resolve(repository, version, usage):
    """Only local, BOM-constrained TruffleData artifacts may supply library classes."""
    base = repository / 'dev/elide'

    def variants(name):
        metadata = base / name / version / f'{name}-{version}.module'
        return json.loads(metadata.read_text())['variants']

    def select(items, category, docs=None):
        item, = [item for item in items
                 if item['attributes'].get('org.gradle.usage') == usage
                 and item['attributes'].get('org.gradle.category') == category
                 and item['attributes'].get('org.gradle.docstype') == docs]
        return item

    bom = select(variants('truffledata-bom'), 'platform')
    managed = {d['module']: d['version']['requires'] for d in bom['dependencyConstraints']
               if d['group'] == 'dev.elide'}
    if managed != {'truffledata-' + m: version for m in MODULES if m != 'bom'}:
        raise ValueError('Incorrect staged BOM constraints for ' + usage)

    jars = {}
    pending = ['truffledata-' + m for m in (*CONSUMERS, 'core', 'kdl', 'cbor', 'capnp', 'jvm', 'v8')]
    while pending:
        name = pending.pop()
        if name in jars:
            continue
        items = variants(name)
        library = select(items, 'library')
        attrs = library['attributes']
        if attrs.get('org.gradle.libraryelements') != 'jar' or attrs.get('org.gradle.jvm.version') != 25:
            raise ValueError('Incorrect JVM library variant for ' + name)
        for dep in library['dependencies']:
            if dep['group'] == 'dev.elide':
                if dep['version']['requires'] != managed[dep['module']]:
                    raise ValueError('Unmanaged dependency in ' + name)
                pending.append(dep['module'])
        for kind in (None, 'sources', 'javadoc') if usage == 'java-runtime' else (None,):
            variant = select(items, 'documentation', kind) if kind else library
            suffix = f'-{kind}.jar' if kind else '.jar'
            filename = f'{name}-{version}{suffix}'
            path = base / name / version / filename
            if variant['files'] != [{'name': filename, 'url': filename}] or not path.is_file():
                raise ValueError('Incorrect staged file for ' + filename)
            if not kind:
                jars[name] = path
    required = {'truffledata-' + m for m in ('arrow-bindings', 'grpc-bindings', 'toml-bindings',
                'rkyv-bindings', 'protobuf-runtime', 'json', 'json-bindings', 'tape')}
    if not required.issubset(jars):
        raise ValueError('Missing staged transitive dependencies: ' + str(required - jars.keys()))
    return list(jars.values())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--repository', type=Path, required=True)
    parser.add_argument('--version', required=True)
    parser.add_argument('--peers', type=Path, required=True)
    args = parser.parse_args()
    validate_version(args.version)
    api = resolve(args.repository, args.version, 'java-api')
    runtime = resolve(args.repository, args.version, 'java-runtime')
    peers = args.peers.read_text().splitlines()
    if not peers or any(not Path(p).is_file() or 'truffledata-' in Path(p).name for p in peers):
        raise ValueError('Expected only pinned external peer jars')
    classifier = {
        ('Darwin', 'arm64'): 'macos-aarch64',
        ('Linux', 'x86_64'): 'linux-x86_64',
        ('Linux', 'aarch64'): 'linux-aarch64',
    }[platform.system(), platform.machine()]
    extension = CLASSIFIERS[classifier][0]
    jdk = Path(os.environ['JAVA_HOME']) / 'bin'
    with tempfile.TemporaryDirectory() as tmp:
        core = Path(tmp) / 'Consumer.java'
        core.write_text('''import dev.elide.truffledata.Field;
import dev.elide.truffledata.Schema;
public class Consumer {
  public static void main(String[] args) {
    Schema schema = Schema.of(Field.requiredLong("first"), Field.requiredLong("second"));
    if (schema.indexOf("second") != 1 || schema.indexOf("absent") != -1) throw new AssertionError();
  }
}
''')
        sources = [ROOT / 'tools/release' / (name + '.java')
                   for name in CONSUMERS.values() if name != 'Check']
        subprocess.run([jdk / 'javac', '-proc:none', '-d', tmp,
                        '-cp', os.pathsep.join(map(str, api + peers)), core,
                        ROOT / 'http/src/test/java/Check.java',
                        ROOT / 'benchmarks/fixtures/SampleSchema.java', *sources], check=True)
        run = [jdk / 'java', '--enable-native-access=ALL-UNNAMED',
               '-cp', os.pathsep.join(map(str, [tmp] + runtime + peers))]
        subprocess.run(run + ['Consumer'], check=True)
        for module, entry in CONSUMERS.items():
            name = 'truffledata-' + module
            lib = args.repository / 'dev/elide' / name / args.version / (
                f'{name}-{args.version}-{classifier}{extension}')
            subprocess.run(run + [entry, lib.resolve(strict=True)], check=True)
    print('Staged metadata and JVM consumers passed for', classifier)


if __name__ == '__main__':
    main()
