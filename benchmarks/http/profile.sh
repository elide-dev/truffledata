#!/usr/bin/env bash
# Diagnostic twin of static-only. Run after run.sh --prepare to reuse the pinned sources.
set -euo pipefail
: "${JAVA_HOME:?Set JAVA_HOME to GraalVM 25}"
cd "$(dirname "$0")"
out="$PWD/target/profile"
export RUSTFLAGS="-Cforce-frame-pointers=yes -Cdebuginfo=1"
cargo build --locked --release --target-dir "$out"
mkdir -p "$out/classes" "$out/archive"
cp "$out/release/libhead_probe.a" "$out/archive/"
"$JAVA_HOME/bin/javac" -g -d "$out/classes" ../comparison/FixedWork.java StaticProbe.java
"$JAVA_HOME/bin/native-image" -O2 -g --parallelism=6 -H:+UnlockExperimentalVMOptions \
  -H:-StripDebugInfo -H:-DeleteLocalSymbols -H:+PreserveFramePointer --enable-monitoring=jfr,nmt \
  "-H:CLibraryPath=$out/archive" "--native-compiler-options=-I$PWD" \
  -cp "$out/classes" StaticProbe -o "$out/http-fixed-profile"
"$out/release/head-probe" --prepare
