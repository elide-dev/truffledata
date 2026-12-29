#!/usr/bin/env bash
set -euo pipefail
: "${JAVA_HOME:?Set JAVA_HOME to GraalVM 25}"
python3 "$(dirname "$0")/extract.py" "$@"
cd "$(dirname "$0")"
cargo build --release --locked
mkdir -p archive
cp target/release/libhead_probe.a archive/
"$JAVA_HOME/bin/javac" StaticProbe.java
"$JAVA_HOME/bin/native-image" -O2 --parallelism=6 -H:+UnlockExperimentalVMOptions \
  "-H:CLibraryPath=$PWD/archive" "--native-compiler-options=-I$PWD" -cp . StaticProbe -o static-only
target/release/head-probe >rust.csv
./static-only >static.csv
./static-only >static-repeat.csv
python3 compare.py rust.csv static.csv static-repeat.csv
