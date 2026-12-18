# Performance priorities

SVM / GraalVM Native Image is the production performance target. The JVM is a
correctness and test target. This is the user's explicit priority, reaffirmed
2026-11-08, and supersedes older plans that made JVM performance a release or
optimization-admission gate.

- Retain measured SVM improvements even when JVM throughput or latency worsens.
  Record the JVM measurements honestly; they do not veto an SVM improvement.
- Keep JVM correctness, API, ownership/lifetime, and coverage tests. Performance
  priority never authorizes changing semantics or weakening safety checks.
- Judge performance changes with paired SVM measurements and the existing SVM
  allocation, compiled-graph, and workload contracts. Distinguish native producer
  probes, instruction counts, and end-to-end SVM timings.
- A new priority does not turn an unmeasured candidate or a measured SVM loss into
  a win. Preserve existing no-PGO and prebuilt-native distribution constraints.

Current evidence and workflow checkpoints are in
`docs/superpowers/plans/2026-11-08-release-resume.md`. Follow its serialized Bazel
and stay-local rules; do not push, dispatch CI, or publish without user instruction.

# 0.10.0 release authorization

Sam subsequently authorized releasing the current work as `0.10.0` to unblock
TruffleCEL and Elide `1.6.3`. This authorizes the necessary branch push, PR/CI,
merge, signed tag, Maven/Central publication and GitHub release, followed by public
artifact verification. It supersedes the preceding stay-local/pause restriction
for this release. No additional permission round is needed for these steps.

Record measured performance gains and open gaps honestly. The remaining
performance goals are deferred from this unblock release; future approaches are
hypotheses, not committed outcomes. Standalone Buffa Cargo completion remains
follow-up work and must not be advertised as complete. Correctness, ownership,
safety, artifact integrity and existing graph/allocation contracts remain intact.

Keep bench charts current using the preserved measured data. Reuse the recent
qualification; do not repeat broad benchmarks or extensive validation without a
new change or failure that warrants it. Run focused checks for release fixes and
validate the staged/published artifacts. Resume hill-climbing after the release
as a separate tranche.

## Release completion

0.10.0 is released on Elide Maven and GitHub from signed tag `v0.10.0` at
`32a5f1946f4107831aa68d9594122de0a83c8d7a`. Normal candidate/main CI and actual
staged/public artifact checks passed. Sonatype validated the signed bundle, then
blocked publication on the organization's monthly release-size quota. Sam explicitly
selected “Finish release; defer Central.” Keep #28 open; do not retry Central or
start another hill-climbing tranche without a new instruction. #37/#38 and the
recorded performance investigations remain future work. Release receipts are in
`benchmarks/results/release-0.10.0/`.

# 0.11.0 release authorization

On 2026-11-09 Sam instructed: "i want to get truffledata out, let's settle and green
and merge and release". That authorizes settling the beat-stock-svm tranche (CSV wave
4 and WS12 merged; WS13 deferred), including the reviewed bot fixes #53–#56 and
#58–#61 (#57 was excluded: protobuf-java's generated code keeps the last map value,
and #57 deviates from that), PR/CI, merge, signed tag `v0.11.0`, Elide Maven and
GitHub publication, and public artifact verification. (Update 2026-11-09 16:14 PST: Sam
then merged #57 to main himself as `1158dc93`, so 0.11.0 includes it; the deviation from
protobuf-java generated code for invalid-then-valid entries is known and recorded.) Central stays deferred under
#28 until the quota resets (2026-12-01). The same evidence, safety and
honest-reporting rules as 0.10.0 apply.

## 0.11.0 landing and what still gates publication (2026-11-09)

Sam's later instructions on 2026-11-09, in order: "let's finish and then publish" (finish the
Myna Truffle cells adoption on all four seams first); "hold on final benchmarks, as myna is
releasing fixes in 0.16.0"; "get this landed". PR #67 therefore lands the cells routes for Buffa,
JSON, YAML and CSV with every `truffledata.<format>.cells` flag default off, on Myna 0.14.0.

Do not publish 0.11.0 until: Myna 0.16.0 is pinned and the cells routes are rebuilt on it; the
paired SVM measurements (flag on vs off) are recorded and each flag's default is ruled by Sam's
rule (default on only if cells beat the baseline on SVM); and the JSON, YAML and CSV cells
artifacts are wired into release packaging. `LEDGER.md` ("Current state") has the evidence, the
open items and the commands. After the release: re-run the benchmarks, cut new benchmark cards
for the README, and clean up the README.

## 0.11.0 release completion (2026-11-09)

Sam then instructed: "finish the release at `0.11.0`. we can benchmark it after. downstream libs
are waiting", and "keep going until it's published". 0.11.0 is released on Elide Maven and GitHub
from signed tag `v0.11.0` at `ae32c97df70795bf5e3f9ee3909a3724fd23ce1f`, on Myna 0.16.0 with all
four cells routes on `invoke` and the 29-library packaging. Every `truffledata.<format>.cells`
flag is default off: Buffa, YAML and CSV measured as ties
(`benchmarks/results/cells-flag-9570099/`); the JSON route is not timed (its probe is on branch
`bench/json-document-probe`, never built). Central validated the bundle and blocked publication on
the quota again; #28 stays open, do not retry before 2026-12-01 without instruction. Receipts are
in `benchmarks/results/release-0.11.0/`.

Open after the release: a YAML fuzz finding in rapidyaml on main (see the receipts README; not
fixed in 0.11.0); the JSON cells timing; then, as Sam listed, re-run the benchmarks, new
benchmark cards for the README, and the README cleanup. Do not start these without instruction.

# 0.12.0 release authorization (2026-11-11)

Sam instructed: "adopt latest myna plz and make main green", then "adopt the latest myna features
and push that as a pr", then "OK, let's get it green on main, re-bench, update charts preserving
style in readme, and release". That authorizes: merging #96 (Myna 0.18.0 cells ownership) after
green CI, a fresh single-host capture on unclemax of the four comparison suites at the release code
(`c378d6d8`), new README cards in the 0.11.0 card style (`tools/bench/plot_cards.py`), the release
PR/CI/merge, signed tag `v0.12.0`, Elide Maven and GitHub publication, and public artifact
verification. Central stays deferred under #28 until the quota resets (2026-12-01); do not retry
it without instruction. The same evidence, safety and honest-reporting rules apply. Every
`truffledata.<format>.cells` flag stays default off (no new paired flag measurement was taken).

## 0.12.0 release completion (2026-11-12)

0.12.0 is released on Elide Maven and GitHub from signed tag `v0.12.0` at
`c378d6d837a248f19fcc12fcff8799415695f244` (Sam: tag the green commit; notes and cards may follow on
main). At Sam's instruction the publish skipped the gates main CI had already run and kept only the
per-platform consumer gates. Central was not attempted (#28, quota resets 2026-12-01). README cards
are a fresh unclemax capture at the tag. Receipts: `benchmarks/results/release-0.12.0/`. Open: the
rapidyaml fuzz finding; adopting typed `execute*` with lent segments on the HotSpot routes (proposed,
not authorized).

# 0.13.0 release authorization (2026-11-12)

Sam instructed: "let's get both merged and a release issued. call Bebop experimental in the readme
with a pretty admonishment. Clean up the artifacts table". That authorizes: merging #101 (sanitizer
toolchain pin) and #100 (experimental Bebop) after green CI, the release PR/CI/merge, signed tag
`v0.13.0`, Elide Maven and GitHub publication, and public artifact verification. Central stays
deferred under #28 until the quota resets (2026-12-01); do not retry it without instruction. The
same evidence, safety and honest-reporting rules apply.

0.13.0 publishes `truffledata-bebop` (pure Java, experimental) as the thirtieth library. The
native Bebop validator (`//bebop/native`, `//bebop/kernel`) is not published and stays opt-in in
the repository: no paired SVM measurement exists, so there is no performance claim and no default
change. No benchmark capture was taken for this release.

Sam also instructed (2026-11-12): never add `Co-Authored-By` trailers for Claude to commits.

## 0.13.0 release completion (2026-11-12)

0.13.0 is released on Elide Maven and GitHub from signed tag `v0.13.0` at
`6b6c78d09812f54e04a9e8afa571a393390720b8`. As for 0.12.0, the publish skipped the gates main CI
had already run and kept the per-platform consumer gates. Central was not attempted (#28, quota
resets 2026-12-01). The public artifacts were verified against the staged bytes, and the public
`truffledata-bebop` jar passed a consumer check. Receipts: `benchmarks/results/release-0.13.0/`.
Open: the rapidyaml fuzz finding; for Bebop, a `.bop` parser, a set convention for `.bop` sources,
a strict rule for `@flags` enums, registration in the root source-policy and JIT-matrix tests, and
any SVM measurement (none exists, so the native validator stays unpublished and opt-in).

# 0.13.1 release authorization (2026-11-13)

Sam instructed: "let's crunch through these on an integration branch, and get it merged and
released." That authorizes: the integration branch `integration/0.14.0` (named before the version
was chosen) carrying the open fix PRs #79–#83, the doc PRs #85–#87, #99 and #103, the 0.12.0 bench
cards #98 and the rapidyaml fix for #72/#73; the release PR/CI/merge, signed tag `v0.13.1` (a
fixes-only release, so a patch version), Elide Maven and GitHub publication, and public artifact
verification. Central stays deferred under #28 until the quota resets (2026-12-01); do not retry it
without instruction. The same evidence, safety and honest-reporting rules apply. No benchmark
capture is taken for this release. Never add `Co-Authored-By` trailers for Claude.

## 0.13.1 release completion (2026-11-13)

0.13.1 is released on Elide Maven and GitHub from signed tag `v0.13.1` at
`1f3845bd60b8c658bf833f300e09caad49923c21`. Main CI and Untrusted input passed on that commit; the
publish skipped the gates they had run and kept the per-platform consumer gates. Central was not
attempted (#28, quota resets 2026-12-01). The public artifacts were verified against the staged
bytes. Receipts: `benchmarks/results/release-0.13.1/`. Open: reporting the rapidyaml finding
upstream; #89; the Bebop and performance follow-ups listed under 0.13.0.

# 0.14.0 release authorization (2026-11-16)

Sam instructed: "myna `0.19.0` is out, and we should fix any other bugs and cut a release of
`truffledata`". That authorizes: pinning Myna 0.19.0 (replacing the unreleased stack pin of #121),
fixing the open bug #112, the release PR/CI/merge, signed tag `v0.14.0`, Elide Maven and GitHub
publication, and public artifact verification. Central stays deferred under #28 until the quota
resets (2026-12-01); do not retry it without instruction. The same evidence, safety and
honest-reporting rules apply. No benchmark capture is taken; there is no performance claim. Never
add `Co-Authored-By` trailers for Claude.

# 0.16.0 release authorization (2026-11-26)

Sam instructed: "we need to bump to toolchain `2026.11.7` (as applicable), bump gvm to `.33`, then
issue a release". The toolchain was already pinned to 2026.11.7 by 0.15.0, so this authorizes:
pinning Elide GraalVM 25.5.5-elide.33 (CE and EE dists, sha256-pinned) and repinning
`maven_install.json`, the release PR/CI/merge, signed tag `v0.16.0` (the BOM-managed GraalVM
versions and consumer repository URL change, so a minor version), Elide Maven and GitHub
publication, and public artifact verification. Myna stays at 0.20.0 (0.21.0 was not requested).
Central stays deferred under #28; do not retry it without instruction. No benchmark capture is
taken; there is no performance claim. Never add `Co-Authored-By` trailers for Claude.

## 0.16.0 release completion (2026-11-26)

0.16.0 is released on Elide Maven and GitHub from signed tag `v0.16.0` at
`a46989237c491a0ecb7731c352c2a30441c14c3f` (#128). Main CI and Untrusted input passed on that
commit; as before, the publish skipped the gates they had run and kept the per-platform consumer
gates, with the macOS gates and natives on the self-hosted executor (`--config=remote_macos`) from a
Linux host via `MACOS_NATIVES`. Central was not attempted (#28). Receipts:
`benchmarks/results/release-0.16.0/`. Host notes for Linux publishers: the root volume refused
writes past ~8 GB while `df` showed free space, so the publish used
`--output_user_root=/build/caches/bazel/truffledata`; GitHub asset uploads stalled until a route
with a lower MTU was added for `uploads.github.com` (path-MTU black hole on that route).

# 0.17.0 release authorization (2026-11-26)

Sam instructed: "`0.22.0` of Myna is out, we should bump and issue another release and this time
fucking finish". That authorizes: pinning Myna 0.22.0 and regenerating/re-vendoring the bindings,
the release PR/CI/merge, signed tag `v0.17.0`, Elide Maven and GitHub publication through to a
complete, non-draft GitHub release, and public artifact verification. Central stays deferred under
#28; do not retry it without instruction. No benchmark capture is taken; there is no performance
claim. Never add `Co-Authored-By` trailers for Claude.

## 0.17.0 release completion (2026-11-26)

0.17.0 is released on Elide Maven and GitHub from signed tag `v0.17.0` at
`4d4c47488ecf2b6a675de57b3811528c8a92fc3b` (#129), on Myna 0.22.0. Main CI and Untrusted input
passed on that commit; the publish skipped the gates they had run and kept the per-platform consumer
gates (macOS on `--config=remote_macos`). Central was not attempted (#28). The public Maven files and
all 92 GitHub assets were verified against the staged bytes. Receipts:
`benchmarks/results/release-0.17.0/`. When a release bumps the module version, refresh
`MODULE.bazel.lock` with a build before pushing: the benchmark simulation job fails if the lockfile
changes during its build.

# 0.18.0 release authorization (2026-11-27)

Sam instructed: "can we build against `myna`'s upcoming `0.23.0` release, then pin when it's
released, and release ourselves? ... `trufflecel` and downstream from that `elide` are waiting on
us", then "toolchain `2026.11.8`, gvm `.33`, are both also out" and to adopt Myna's new features and
re-seam. Sam then chose "release bump first": 0.18.0 pins Myna 0.23.0 and Elide toolchain 2026.11.8
(GraalVM is already on 25.5.5-elide.33) and regenerates/re-vendors the bindings; adopting Myna's
Truffle upcall cells and receiver-bound upcalls (a new, opt-in native-to-guest delivery route) is a
separate follow-up, not part of 0.18.0. This authorizes building against the unreleased Myna tag
commit (`6dcdd38`, GitHub archive), swapping in the released `myna-source-0.23.0.tar.gz` once Myna
publishes it, the release PR/CI/merge, signed tag `v0.18.0`, Elide Maven and GitHub publication
through to a complete, non-draft GitHub release, and public artifact verification. Do not tag or
publish on the unreleased archive pin. (Myna published 0.23.0 at 2026-11-27 19:45 UTC; the
release tarball matches its `SHA256SUMS` and the tag archive's contents, and is now pinned.) Central stays deferred under #28; do not retry it without
instruction. No benchmark capture is taken; there is no performance claim. Never add
`Co-Authored-By` trailers for Claude.

# 0.19.0 release authorization (2026-11-30)

Sam requested “cut a release” after #134, #135 and #136 landed on green main. The seven-format
build-time plan generator and experimental Bazel readers are new features, so the release version
is 0.19.0. This authorizes the release PR, CI, merge, signed tag, Elide Maven and GitHub publication
and public artifact verification. Central stays deferred under #28. Use the existing November 30
benchmark capture for this release.

# 0.20.0 release authorization (2026-12-02)

Sam requested reader jars for non-Bazel consumers and selected “Publish a new release”.
0.20.0 ships the experimental Cap’n Proto and rkyv readers, rkyv bindings and native
classifiers through Elide Maven and GitHub. Central stays deferred under #28.

# 0.21.0 release authorization (2026-12-02)

Sam requested shipping the KDL integration to Maven like the other readers. Version
0.21.0 adds the experimental KDL 2 reader to the BOM and the signed Elide Maven
release. Serialize publication after 0.20.0. Central remains deferred under #28.

# 0.22.0 release authorization

Sam requested the GraalVM 25.6.0-elide.6, Myna and Elide toolchain 2026.12.1
dependency refresh and selected “Merge after green CI and publish to Elide Maven
and GitHub”. This authorizes the release PR, green CI, merge, signed tag,
publication and public artifact verification. Central remains deferred under #28.

# 0.23.0 release authorization

Sam requested GraalVM 25.6.0-elide.10, the latest Elide toolchain and Myna,
and updates to the Rust and Maven dependencies touched by the refresh. Release
0.23.0 uses toolchain 2026.12.2 and Myna 0.25.0. Use the shared release signer
for the tag, Maven payloads and GitHub downloads. Publish to Elide Maven and
GitHub after green CI and verify the public files. Central remains deferred
under #28.

# 0.24.0 release authorization (2026-12-16)

Sam requested the integration fixes, Myna 0.28.0, Banda via Bazelisk and rules_elide
for Java compilation, then instructed “no benchmarks right now here please, just
ship a release and let CI verify”. Land #182 after green CI, use the shared signer
for the tag, Maven payloads and GitHub downloads, publish to Elide Maven and
GitHub, and verify the public artifacts. Leave Central deferred under #28.

# 0.25.0 release authorization

Sam requested grpc-java and native-buffer embedder integration and selected
“Also cut a signed TruffleData release to Elide Maven and GitHub”. Land the
0.25.0 feature release after green CI, use the shared signer for the tag and
both distributions, and verify public artifacts. Central remains deferred under
#28. Socket ownership and the Rust transport belong in Bemo or Elide.

# 0.26.0 release authorization

Sam requested shipping and releasing TruffleData's RPC contracts, guest reply
conversion, JVM, TypeScript and Python generation, Buffa integration and continuous
measurements. This authorizes the PR, green CI, merge, shared signed tag, Elide
Maven and GitHub publication and public verification. Central stays deferred
under #28. Elide transport work is tracked in elide-dev/runtime#3958.

# 0.27.0 release authorization

Sam requested the protobuf and JSON performance work “in the next release”.
Use paired Native Image evidence for performance decisions. Land after green
CI, use the shared release signer for the tag and both distributions, publish
to Elide Maven and GitHub and verify the public artifacts. Central remains
deferred under #28. Keep transport implementation outside TruffleData.

# 0.28.0 release authorization

Sam requested including #107, fixing filed bugs, updating dependencies and issuing
a release after green main CI. Track Trufflecheck separately. Use the shared signer
for the tag, Elide Maven and GitHub, verify the published artifacts and keep Central
deferred under #28. Do not move builds or staging to unclemax without permission.
Sam subsequently requested reviewing and enhancing #210 for this release.
The paired direct Native Image measurements are recorded in #210. CodSpeed's
#107 wall-time alert compared unlike machines across all 13 changed cases.

# 0.28.1 release authorization

Sam requested Myna 0.28.1, a direct push to main once Myna is public, and a
TruffleData 0.28.1 release after green main checks. Use the shared release signer
for the tag and both distributions. Verify the public Elide Maven and GitHub files.
Central remains deferred under #28. Keep work local to this Mac and standard CI
and BuildBuddy workers. Do not use unclemax without Sam's permission.
