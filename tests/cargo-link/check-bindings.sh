#!/usr/bin/env bash
# Compare both Rust ABI classes and both folded C headers to the exact generator
# that produces the Java bindings. Run from the root on Linux x86-64.
set -euo pipefail
buffa=protobuf-buffa/native
bindings=("//$buffa:generated/seam_types.rs" "//$buffa:generated/seam_impl.rs")
bazel build "${bindings[@]}" //json/native:generated/seam.h //csv/native:generated/seam.h
for module in json csv; do
  header="$module/native/generated/seam.h"
  cmp "bazel-bin/$header" "$module/native/crate/vendor/$header"
done
cmp "bazel-bin/$buffa/generated/seam_types.rs" "$buffa/cargo/seam_types.rs"
cmp "bazel-bin/$buffa/generated/seam_impl.rs" "$buffa/cargo/seam_impl.rs"
bazel build --platforms=//bazel/platforms:rbe_linux_arm64 "${bindings[@]}"
cmp "bazel-bin/$buffa/generated/seam_types.rs" "$buffa/cargo/aapcs64.rs"
cmp "bazel-bin/$buffa/generated/seam_impl.rs" "$buffa/cargo/aapcs64_impl.rs"
