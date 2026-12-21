#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
export CARGO_TARGET_DIR="$PWD/target"
cargo build --locked
"${CXX:-c++}" check.cc target/debug/libtruffledata_link_check.a -lpthread -ldl -o target/link-check
target/link-check
