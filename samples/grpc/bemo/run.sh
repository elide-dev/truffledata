#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../../.."
case "$(uname -sm)" in
  "Darwin arm64") platform=osx-aarch64; classifier=macos-aarch64; ext=dylib ;;
  "Linux x86_64") platform=linux-x86_64-gnu; classifier=linux-x86_64; ext=so ;;
  *) echo "No qualified Bemo classifier for this platform" >&2; exit 1 ;;
esac
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
case "${1:-jvm}" in
  jvm) backend=bemo-ffm; main=Jvm ;;
  native) backend=bemo-native-image; main=Native ;;
  *) echo "usage: $0 [jvm|native]" >&2; exit 1 ;;
esac
modules=(core tape json json-bindings truffle protobuf protobuf-runtime grpc-bindings grpc)
"${BAZEL:-bazelisk}" build --config=local //samples/grpc //tools/release:{core,tape,json,json-bindings,truffle,protobuf,protobuf-runtime,grpc-bindings,grpc}_binary //tools/release:grpc
mvn -q -f samples/grpc/bemo/pom.xml "-Dplatform=$platform" "-Dbackend=$backend" \
  org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath "-Dmdep.outputFile=$tmp/cp"
# Use the sample application and its external libraries with the staged Maven JARs.
sample=bazel-bin/samples/grpc/grpc.runfiles
jars=$(awk '/^(rules_jvm_external.*\.jar|_main\/samples\/grpc\/libhealth.jar) / {sub(/^[^ ]+ /,""); print}' "${sample}_manifest" | paste -sd : -)
jdk=$(dirname "$(realpath "$sample"/rules_graalvm*/bin/java)")
cp="$tmp:$jars:$(cat "$tmp/cp")"
version=$(awk '/build_setting_default =/ {print $3;exit}' tools/release/BUILD.bazel | tr -d '"')-SNAPSHOT
for module in "${modules[@]}"; do
  jar="bazel-bin/tools/release/$module/dev/elide/truffledata-$module/$version/truffledata-$module-$version.jar"
  test -f "$jar"
  cp="$cp:$jar"
done
"$jdk/javac" -cp "$cp" -d "$tmp" samples/grpc/bemo/{BemoHttp2,BemoHealth,"$main"}.java
prefix="bazel-bin/tools/release/grpc/dev/elide/truffledata-grpc/$version/truffledata-grpc-$version-$classifier"
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=localhost \
  -addext 'subjectAltName=IP:127.0.0.1,DNS:localhost' -keyout "$tmp/key.pem" -out "$tmp/cert.pem" 2>"$tmp/openssl.log" || { cat "$tmp/openssl.log"; exit 1; }
if [[ $main == Jvm ]]; then
  "$jdk/java" --enable-native-access=ALL-UNNAMED -cp "$cp" Jvm "$prefix.$ext" "$tmp/cert.pem" "$tmp/key.pem"
else
  archive=$(tr : '\n' < "$tmp/cp" | grep "/bemo-native-image-.*-$platform.jar$")
  unzip -q "$archive" "META-INF/native/$platform/*" -d "$tmp"
  lib="$tmp/META-INF/native/$platform"
  cp "$prefix.a" "$lib/libtruffledata_grpc.a"
  "$jdk/native-image" -Ob --parallelism=6 \
    -H:+UnlockExperimentalVMOptions "-H:CLibraryPath=$lib" "--native-compiler-options=-I$lib" \
    -cp "$cp" -o "$tmp/health" Native
  "$tmp/health" "$tmp/cert.pem" "$tmp/key.pem"
fi
