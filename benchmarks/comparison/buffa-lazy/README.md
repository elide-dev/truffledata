# Buffa 0.9.2 lazy views (#88)

Keep the strict slab decoder. The generated lazy view is useful for a different
contract where consumers accept errors during field access. In this probe
`08 07 1a 03 0a 01 ff` yields ID 7 through `RowLazyView::decode_lazy`.
Reading the singular child or calling `to_owned_message` then fails on malformed
UTF-8. Both the eager view and TruffleData's borrowed lazy projection reject
the input up front. The projection still validates omitted subtrees.

Reproduce with protoc and the repository Rust toolchain from this directory.

```sh
cargo test --release --locked compare_lazy -- --nocapture
```

The probe builds the production decoder as a separate Cargo test target. It uses
`buffa_build::Config::generate_views(true).lazy_views(true)` for the schema
in `probe.proto`. The schema matches the production decoder test's
`projected_schema()`. The generated Rust types require a schema at build time.
They cannot replace descriptor-driven runtime plans directly.

## Native producer observations

Apple silicon macOS, five rounds of 20,000 operations on the same 121-byte wire
with one child and 16 repeated children. [Raw samples](macos-arm64.txt) give
the elapsed time per operation for each round. The allocation counter samples
one separate invocation. These numbers exclude the Java guest, Myna transitions
and wrapper creation. No end-to-end SVM speedup is inferred.

| Operation | Median ns | Rust allocations |
|---|---:|---:|
| Strict borrowed projection via small C ABI, preallocated output, read ID | 443.5 | 0 |
| Generated eager view and ID | 248.9 | 4 |
| Generated lazy view and ID, deferred child validation | 115.5 | 3 |
| Construct lazy view | 117.4 | 3 |
| Construct and read first child count | 129.7 | 3 |
| Read child count from an existing view | 8.3 | 0 |
| Construct and sum all child counts and ID | 280.3 | 3 |
| Detach existing lazy view into an owned message | 450.3 | 18 |

The lazy view retains the input and 144 inline bytes plus heap storage for
deferred ranges. The projected slab uses 408 bytes plus the borrowed input.
The owned slab uses 816 bytes. The count sum consumes every child but skips
their labels. Warm access decodes the borrowed range again.

Buffa merges singular fragments on access. Oneof message variants, groups
and message map values use eager views. Per-subtree budget tracking and
fragment replay cannot certify the shared limits or unknown fields for a
TruffleData row. A Myna adapter would need a session-scoped handle, owner and
thread checks on access, eager validation including required fields, and a
fallible detach step before releasing the wire. Calling native code for each
field would add transitions. A bulk adapter would still have to produce a
checked representation. Given the failing validation contract, this experiment
stops before exposing borrowed views through Myna or measuring them in SVM.
