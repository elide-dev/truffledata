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
cargo test --locked --manifest-path native/Cargo.toml
cargo build --locked --release --manifest-path native/Cargo.toml --target-dir "$tmp/target"
lib="$tmp/target/release/libtruffledata_http"
"$JAVA_HOME/bin/javac" -d "$tmp" src/main/java/dev/elide/truffledata/http/*.java src/test/java/*.java
"$JAVA_HOME/bin/java" --enable-native-access=ALL-UNNAMED -cp "$tmp" Check "$lib.$ext"
cp "$lib.a" "$tmp/"
"$JAVA_HOME/bin/native-image" -Ob --parallelism=6 -H:+UnlockExperimentalVMOptions "-H:CLibraryPath=$tmp" \
  "--native-compiler-options=-I$PWD/native" -cp "$tmp" StaticCheck -o "$tmp/check"
"$tmp/check"
