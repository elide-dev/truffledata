#!/usr/bin/env python3
"""Consume staged core and reader jars using Gradle metadata only, including documentation variants."""
import argparse
import json
import os
import platform
import shutil
from pathlib import Path
import subprocess
import tempfile

from maven_repo import validate_version

BUILD = '''
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.DocsType
import org.gradle.api.attributes.Usage
plugins { id 'application' }
def coordinates = new groovy.json.JsonSlurper().parse(file('coordinates.json'))
repositories {
    exclusiveContent {
        forRepository {
            maven { url = uri(coordinates.repository); metadataSources { gradleMetadata() } }
        }
        filter { includeGroup 'dev.elide' }
    }
    maven { url = 'https://maven.elide.dev/gvm-elide/25.7.0-elide.16' }
    mavenCentral()
}
configurations {
    arrowNative
    grpcNative
    httpNative
    rkyvNative
    tomlNative
}
dependencies {
    implementation platform('dev.elide:truffledata-bom:' + coordinates.version)
    implementation 'dev.elide:truffledata-core'
    implementation 'dev.elide:truffledata-arrow'
    implementation 'dev.elide:truffledata-grpc'
    implementation 'dev.elide:truffledata-http'
    implementation 'dev.elide:truffledata-cbor'
    implementation 'dev.elide:truffledata-kdl'
    implementation 'dev.elide:truffledata-capnp'
    implementation 'dev.elide:truffledata-rkyv'
    implementation 'dev.elide:truffledata-toml'
    arrowNative("dev.elide:truffledata-arrow:${coordinates.version}:${coordinates.classifier}@${coordinates.extension}") { transitive = false }
    grpcNative("dev.elide:truffledata-grpc:${coordinates.version}:${coordinates.classifier}@${coordinates.extension}") { transitive = false }
    httpNative("dev.elide:truffledata-http:${coordinates.version}:${coordinates.classifier}@${coordinates.extension}") { transitive = false }
    rkyvNative("dev.elide:truffledata-rkyv:${coordinates.version}:${coordinates.classifier}@${coordinates.extension}") { transitive = false }
    tomlNative("dev.elide:truffledata-toml:${coordinates.version}:${coordinates.classifier}@${coordinates.extension}") { transitive = false }
}
application { mainClass = 'Consumer' }
tasks.register('readArrow', JavaExec) {
    classpath = sourceSets.main.runtimeClasspath
    mainClass = 'ArrowConsumer'
    jvmArgs '--enable-native-access=ALL-UNNAMED'
    doFirst { args configurations.arrowNative.singleFile.absolutePath }
}
tasks.register('readGrpc', JavaExec) {
    classpath = sourceSets.main.runtimeClasspath
    mainClass = 'GrpcConsumer'
    jvmArgs '--enable-native-access=ALL-UNNAMED'
    doFirst { args configurations.grpcNative.singleFile.absolutePath }
}
tasks.register('readHttp', JavaExec) {
    classpath = sourceSets.main.runtimeClasspath
    mainClass = 'Check'
    jvmArgs '--enable-native-access=ALL-UNNAMED'
    doFirst { args configurations.httpNative.singleFile.absolutePath }
}
tasks.register('readFormats', JavaExec) {
    classpath = sourceSets.main.runtimeClasspath
    mainClass = 'ReaderConsumer'
    jvmArgs '--enable-native-access=ALL-UNNAMED'
    doFirst { args configurations.rkyvNative.singleFile.absolutePath }
}
tasks.register('readToml', JavaExec) {
    classpath = sourceSets.main.runtimeClasspath
    mainClass = 'TomlConsumer'
    jvmArgs '--enable-native-access=ALL-UNNAMED'
    doFirst { args configurations.tomlNative.singleFile.absolutePath }
}
['sources', 'javadoc'].each { kind ->
    configurations.create(kind) {
        canBeConsumed = false
        canBeResolved = true
        attributes {
            attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category, Category.DOCUMENTATION))
            attribute(DocsType.DOCS_TYPE_ATTRIBUTE, objects.named(DocsType, kind))
            attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage, Usage.JAVA_RUNTIME))
        }
    }
    dependencies.add(kind, 'dev.elide:truffledata-core:' + coordinates.version)
}
tasks.register('verifyMetadata') {
    dependsOn 'run', 'readFormats', 'readToml', 'readArrow', 'readGrpc', 'readHttp'
    doLast {
        def paths = [configurations.compileClasspath, configurations.sources, configurations.javadoc,
                     configurations.tomlNative, configurations.arrowNative, configurations.grpcNative, configurations.httpNative]
            .collectMany { it.files }.findAll { it.name ==~ /truffledata-(core|toml|arrow|grpc|http|protobuf-runtime|json|tape)-.*/ }
        file('resolved.json').text = groovy.json.JsonOutput.toJson(paths.collect { it.absolutePath })
    }
}
'''


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--repository', type=Path, required=True)
    parser.add_argument('--version', required=True)
    parser.add_argument('--gradle', default=os.environ.get('GRADLE', 'gradle'))
    args = parser.parse_args()
    validate_version(args.version)
    repository = args.repository.resolve()
    with tempfile.TemporaryDirectory(prefix='truffledata-gradle-') as directory:
        work = Path(directory)
        (work / 'settings.gradle').write_text("rootProject.name = 'truffledata-metadata-consumer'\n")
        (work / 'build.gradle').write_text(BUILD)
        classifier, extension = {
            ('Darwin', 'arm64'): ('macos-aarch64', 'dylib'),
            ('Linux', 'x86_64'): ('linux-x86_64', 'so'),
            ('Linux', 'aarch64'): ('linux-aarch64', 'so'),
        }[(platform.system(), platform.machine())]
        (work / 'coordinates.json').write_text(json.dumps({
            'repository': repository.as_uri(), 'version': args.version,
            'classifier': classifier, 'extension': extension,
        }))
        root = Path(__file__).resolve().parents[2]
        source = work / 'src/main/java'
        source.mkdir(parents=True)
        for path in ('tools/release/ReaderConsumer.java', 'tools/release/TomlConsumer.java',
                     'tools/release/ArrowConsumer.java',
                     'tools/release/GrpcConsumer.java',
                     'http/src/test/java/Check.java',
                     'benchmarks/fixtures/SampleSchema.java'):
            shutil.copy(root / path, source)
        (source / 'Consumer.java').write_text('''import dev.elide.truffledata.Field;
import dev.elide.truffledata.Schema;
public class Consumer {
  public static void main(String[] args) {
    Schema schema = Schema.of(Field.requiredLong("first"), Field.requiredLong("second"));
    if (schema.indexOf("second") != 1 || schema.indexOf("absent") != -1) throw new AssertionError();
    System.out.println("GRADLE_METADATA_OK");
  }
}
''')
        subprocess.run([args.gradle, '--no-daemon', '--console=plain', '--project-dir', str(work),
                        '--gradle-user-home', str(work / 'gradle-home'), 'verifyMetadata'], check=True)
        paths = [Path(p) for p in json.loads((work / 'resolved.json').read_text())]
        expected = {
            f'truffledata-{module}-{args.version}{suffix}': 'truffledata-' + module
            for module, suffixes in (
                ('core', ('.jar', '-sources.jar', '-javadoc.jar')),
                ('arrow', ('.jar', f'-{classifier}.{extension}')),
                ('grpc', ('.jar', f'-{classifier}.{extension}')),
                ('http', ('.jar', f'-{classifier}.{extension}')),
                ('arrow-bindings', ('.jar',)),
                ('grpc-bindings', ('.jar',)),
                ('protobuf-runtime', ('.jar',)),
                ('json', ('.jar',)),
                ('json-bindings', ('.jar',)),
                ('tape', ('.jar',)),
                ('toml', ('.jar', f'-{classifier}.{extension}')),
                ('toml-bindings', ('.jar',)),
            ) for suffix in suffixes
        }
        if {p.name for p in paths} != set(expected):
            raise RuntimeError('Gradle did not select the expected jars and native libraries')
        for path in paths:
            staged = repository / 'dev/elide' / expected[path.name] / args.version / path.name
            if path.read_bytes() != staged.read_bytes():
                raise RuntimeError('Gradle did not consume staged bytes: ' + path.name)
        print('Gradle consumed staged metadata, BOM constraints, binary, sources and Javadocs')


if __name__ == '__main__':
    main()
