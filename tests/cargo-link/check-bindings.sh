#!/usr/bin/env bash
# Compare both Rust ABI classes and both folded C headers to the exact generator
# that produces the Java bindings. Run from the root on Linux x86-64.
set -euo pipefail
bindings=(//{arrow,protobuf-buffa,toml}/native:generated/seam_{types,impl}.rs)
bazel build "${bindings[@]}" //json/native:generated/seam.h //csv/native:generated/seam.h
for module in json csv; do
  header="$module/native/generated/seam.h"
  cmp "bazel-bin/$header" "$module/native/crate/vendor/$header"
done
for module in arrow/native protobuf-buffa/native toml/native; do
  cmp "bazel-bin/$module/generated/seam_types.rs" "$module/cargo/seam_types.rs"
  cmp "bazel-bin/$module/generated/seam_impl.rs" "$module/cargo/seam_impl.rs"
done
bazel build --platforms=//bazel/platforms:rbe_linux_arm64 "${bindings[@]}"
for module in arrow/native protobuf-buffa/native toml/native; do
  cmp "bazel-bin/$module/generated/seam_types.rs" "$module/cargo/aapcs64.rs"
  cmp "bazel-bin/$module/generated/seam_impl.rs" "$module/cargo/aapcs64_impl.rs"
done
