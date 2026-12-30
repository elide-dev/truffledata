#!/usr/bin/env bash
# Run on an isolated, extracted benchmarks/http copy. Keep the score tree separate.
#   bash build-held.sh /path/to/staged/benchmarks/http
#   cd /path/to/staged/benchmarks/http
#   /usr/bin/time -f %M ./held-image td-detached 8
#   target/release/held > held.tsv
set -euo pipefail
src=$(cd "$(dirname "$0")" && pwd)
cd "${1:?expected a staged benchmarks/http directory}"
test -f src/lib.rs && test -f probe.h && test -s inputs/large-1821 || exit 1
mkdir -p src/bin archive
cp "$src/held.rs" src/bin/held.rs
cat "$src/held.rs" "$src/held-entry.rs" >src/held.rs
grep -Fxq 'mod held;' src/lib.rs || printf '\nmod held;\n' >>src/lib.rs
grep -Fq 'td_held(' probe.h || printf '\nextern int32_t td_held(int32_t, int32_t);\n' >>probe.h
cargo build --release --locked --target-dir target --lib --bin held
if [[ ${2:-} == --cargo-only ]]; then exit 0; fi
: "${JAVA_HOME:?Set JAVA_HOME to GraalVM 25}"
cp target/release/libhead_probe.a archive/
"$JAVA_HOME/bin/javac" -d . "$src/Held.java"
"$JAVA_HOME/bin/native-image" -O2 --parallelism=6 -H:+UnlockExperimentalVMOptions \
  "-H:CLibraryPath=$PWD/archive" "--native-compiler-options=-I$PWD" -cp . Held -o held-image
