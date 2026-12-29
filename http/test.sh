#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
: "${JAVA_HOME:?Set JAVA_HOME to GraalVM 25}"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
case $(uname -s) in
  Darwin) ext=dylib ;;
  Linux) ext=so ;;
  *) exit 1 ;;
esac
cargo test --locked --manifest-path native/Cargo.toml --target-dir "$tmp/target"
cargo build --locked --release --manifest-path native/Cargo.toml --target-dir "$tmp/target"
lib="$tmp/target/release/libtruffledata_http"
# Bazel adds JSpecify for package-info.java. This standalone check needs only GraalVM 25.
"$JAVA_HOME/bin/javac" -d "$tmp/classes" src/main/java/dev/elide/truffledata/http/Http*.java
"$JAVA_HOME/bin/jar" --create --file "$tmp/http.jar" -C "$tmp/classes" .
"$JAVA_HOME/bin/javac" -cp "$tmp/http.jar" -d "$tmp/test" src/test/java/*.java
classpath="$tmp/http.jar:$tmp/test"
"${JVM_HOME:-$JAVA_HOME}/bin/java" --limit-modules java.base,java.net.http \
  --enable-native-access=ALL-UNNAMED -cp "$classpath" Check "$lib.$ext"
link=("-H:CLibraryPath=$tmp")
if [[ ${1:-} == --prelinked ]]; then
  # Match the renamed archive and linker flags supplied by rules_graalvm cc_deps.
  cp "$lib.a" "$tmp/libdep0.a"
  link+=(-J-Dtruffledata.http.prelinked=true -H:NativeLinkerOption=-ldep0)
else
  cp "$lib.a" "$tmp/"
fi
"$JAVA_HOME/bin/native-image" -Ob --parallelism=6 -H:+UnlockExperimentalVMOptions \
  "${link[@]}" -cp "$classpath" StaticCheck -o "$tmp/check"
"$tmp/check"
