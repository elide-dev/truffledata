#!/usr/bin/env bash
# GraalVM passes -no_compact_unwind to Apple's linker. Our statically linked C++
# parsers need unwind tables to catch malformed-input exceptions inside their C ABI.
set -eu
args=()
for arg in "$@"; do
  if [[ "$arg" != "-Wl,-no_compact_unwind" ]]; then
    args+=("$arg")
  fi
done
exec /usr/bin/cc "${args[@]}"
