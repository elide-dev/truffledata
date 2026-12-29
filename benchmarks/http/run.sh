#!/usr/bin/env bash
set -euo pipefail
: "${JAVA_HOME:?Set JAVA_HOME to GraalVM 25}"
prepare=false
if [[ ${1:-} == --prepare ]]; then
  prepare=true
  shift
fi
if [[ ${1:-} != --extracted || $# != 1 ]]; then
  python3 "$(dirname "$0")/extract.py" "$@"
fi
cd "$(dirname "$0")"
cargo build --release --locked --target-dir target
mkdir -p archive
cp target/release/libhead_probe.a archive/
"$JAVA_HOME/bin/javac" -d . ../comparison/FixedWork.java StaticProbe.java
"$JAVA_HOME/bin/native-image" -O2 --parallelism=6 -H:+UnlockExperimentalVMOptions \
  "-H:CLibraryPath=$PWD/archive" "--native-compiler-options=-I$PWD" -cp . StaticProbe -o static-only
if [[ $prepare == true ]]; then
  target/release/head-probe --prepare
  exit 0
fi
target/release/head-probe >rust.csv
./static-only >static.csv
./static-only >static-repeat.csv
python3 compare.py rust.csv static.csv static-repeat.csv
