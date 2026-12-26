# TOML 1.1

Use `//toml` in Bazel or `dev.elide:truffledata-toml:0.30.0` from Elide Maven.
Version 0.30.0 includes the reader and writer, generated
Myna bindings and [prebuilt native libraries](PUBLISHING.md#prebuilt-natives).
The reader uses Rust's `toml_edit` with only the parse feature. The writer
runs in Java and works without loading the native parser.

**Use jars and native files from the same build.** The parser checks the Myna
ABI fingerprint before reading a document. If you tried an earlier snapshot,
refresh the parser library, reader, bindings, core and tape together. A snapshot
version alone does not distinguish local rebuilds.

## Read a document

```java
import dev.elide.truffledata.toml.Toml;
import dev.elide.truffledata.toml.TomlDocument;

var doc = Toml.parse("""
    [server]
    "http.port" = 8080
    started = 2026-01-17T09:10:00-08:00
    [[server.routes]]
    path = "/health"
    """);
var server = doc.root().member("server");
long port = server.member("http.port").longValue();
String path = server.member("routes").element(0).member("path").stringValue();
var started = server.member("started");
assert doc.type(started) == TomlDocument.Type.OFFSET_DATE_TIME;
assert doc.line(started) == 3;
```

`Toml.parse(byte[])` accepts strict UTF-8. The string overload rejects unpaired
surrogates. A `TomlException` reports the zero-based byte offset and one-based
line and UTF-8 byte column for malformed input. Duplicate keys are errors.

The root is a `TapeValue`. Guests can read members and array elements through
Truffle interop. Member lookup takes one decoded key. For example,
`server.member("http.port")` reads a literal key while
`server.member("http").member("port")` follows a dotted path.

| `doc.type(value)` | Access | What is preserved |
| --- | --- | --- |
| `TABLE` | `member(name)`, `keyAt(i)`, `members()` | First mention of each key in the resolved table |
| `ARRAY` | `element(i)`, `elements()` | Order, including arrays of tables |
| `STRING` | `stringValue()` | Decoded Unicode text |
| `INTEGER`, `FLOAT` | `longValue()`, `doubleValue()` | Signed 64-bit integers and binary64 floats, including negative zero, infinities and NaN |
| `BOOLEAN` | `booleanValue()` | True or false |
| `DATE`, `TIME`, `LOCAL_DATE_TIME`, `OFFSET_DATE_TIME` | `stringValue()` | Canonical text with seconds and up to nine fractional digits |

Use `doc.form(value)` to distinguish explicit, implicit, dotted and inline
tables, ordinary arrays and arrays of tables. A key can appear before the
header that defines its table. For example, with `[a.b]` followed by `[a]`,
the root key `a` points at its first mention and the table value points at
the later explicit header. For an implicit table, use the key location.

Use `rawText()` on a scalar or key to recover the original spelling, including
quotes, escapes, underscores and offsets. Use `doc.type(value)` when a guest
needs to distinguish a date from an ordinary string. Reading an offset date-time
as text preserves `-00:00`. Converting it to a Java `OffsetDateTime` loses
the distinction between an unknown offset and a known UTC offset.

## Ownership, errors and limits

Rust resolves tables with `toml_edit` before emitting a bounded packet. The JVM
and Native Image backends consume it with the same compact tape builder and
release it before returning, including on errors. The resulting document owns
its source and decoded values. You can reuse the input buffer after parsing
and share the result across threads. There is no session to close. Ask for
source locations and types using views from the original document. A copy
made with `value.snapshot()` has its own owner.

The reader accepts up to 16 MiB of input, 524,288 lexer tokens including EOF,
64 levels of nesting and a 128 MiB packet. A decoded text token must fit the
tape's 24-bit length. The parser builds an intermediate tree and the tape owns
a copy of decoded text. Depth starts at zero for the root. Each key or array
element adds one level, including the table element of an array of tables.
Size limits bound the data accepted by the adapter. Allow additional memory
for the input, parser tree, packet, line index and resulting tape.

| Failure | What to check |
| --- | --- |
| `TomlException` | Invalid TOML or UTF-8, a duplicate declaration, or a parser limit. Inspect `offset()`, `line()` and `column()`. A duplicate message can also include the earlier line. |
| Other `IllegalArgumentException` from input checks | Input larger than 16 MiB or malformed Java UTF-16 |
| `IllegalStateException` for the library property or ABI | Set the correct path and use matching jars and native files. A failed initial load can be retried. |
| Missing table member | `member(name)` throws `NoSuchElementException`. TOML has no null value. |

## Write data

```java
import java.util.List;
import java.util.Map;

String text = Toml.write(Map.of("server", Map.of(
    "hosts", List.of("localhost", "::1"), "port", 8080)));
```

The Java writer follows map iteration order and quotes keys literally. Nested
maps become inline tables. Values may be strings, booleans, boxed integer and
floating-point primitives, lists, maps with string keys, `LocalDate`, `LocalTime`,
`LocalDateTime` or `OffsetDateTime`. Omit absent fields. Null values, unsupported
types, years outside 0000–9999 and sub-minute offsets are rejected. The writer
checks UTF-8 byte size after escaping, token count and depth as it writes. It
rejects cycles and duplicate string keys even in identity-based maps. Reusing
the same child in several places is allowed and counts once per occurrence.

Use a `LinkedHashMap` for stable ordering. A `Float` uses its shortest
round-trippable decimal representation, which the reader parses as binary64.
The writer creates a new document. It does not retain comments, formatting,
numeric spelling or the original choice of table headers.

## Embed with Cargo

To link the parser into a Rust host with one allocator and panic policy, depend on
the rlib from the same tag as the Java reader. This also covers
`x86_64-pc-windows-msvc` and `x86_64-unknown-linux-musl` without extra prebuilt archives.

```toml
[dependencies]
truffledata-toml = { git = "https://github.com/elide-dev/truffledata", tag = "v0.30.0" }
```

Reference the crate in the host library and retain its three C exports
`td_toml_fingerprint`, `td_toml_parse` and `td_toml_release`. Link that library
once in Native Image. For JVM use, export the same symbols from a shared library
and set `-Dtruffledata.toml.library=/absolute/path/to/library`. Omit the standalone
TOML native library when the host supplies those symbols.

The Cargo build selects the checked-in AAPCS64 bindings on Linux arm64 and the
default fingerprint elsewhere, matching the Java reader. CI compares both with
fresh Myna output. Compatible `toml_edit` 0.25 and `toml_parser` 1.x releases can
unify with the host's dependencies. See the [single-runtime test](../tests/cargo-link/lib.rs)
for the parse and release contract.

## Link and test

The reader jar brings in the bindings, core and tape. Resolve the native file
separately for your target. For a Gradle application on Linux x86-64, pass
`-PtruffleDataRepository=<path-or-url>` and `-PtruffleDataVersion=<version>`
for a Maven repository containing these modules. For the 0.30.0 release use
`-PtruffleDataRepository=https://maven.elide.dev -PtruffleDataVersion=0.30.0`.
This Groovy example uses the matching GraalVM repository.

```groovy
def td = providers.gradleProperty('truffleDataVersion').get()
def tdRepo = providers.gradleProperty('truffleDataRepository').get()
repositories {
    maven { url = uri(tdRepo) }
    maven { url = 'https://maven.elide.dev/gvm-elide/25.7.0-elide.16' }
    mavenCentral()
}
configurations { tomlNative }
dependencies {
    implementation "dev.elide:truffledata-toml:${td}"
    tomlNative("dev.elide:truffledata-toml:${td}:linux-x86_64@so") { transitive = false }
}
tasks.named('run', JavaExec) {
    jvmArgs '--enable-native-access=ALL-UNNAMED'
    doFirst { systemProperty 'truffledata.toml.library', configurations.tomlNative.singleFile.absolutePath }
}
```

Use `linux-aarch64@so` on Linux AArch64 or `macos-aarch64@dylib` on Apple silicon.

* On the JVM pass `--enable-native-access=ALL-UNNAMED` and set
  `-Dtruffledata.toml.library=/absolute/path/to/libtruffledata_toml.so`
  before the first parse. Use the matching `.dylib` on macOS. The binding is
  shared for the life of the JVM.
* For Native Image, add the matching static archive as `libtruffledata_toml.a`
  to the image builder's `-H:CLibraryPath`. With Bazel use
  `//toml/native:truffledata_toml` in `cc_deps`. Both paths check the Myna
  fingerprint before consuming parser output.

## Regression tests and fuzzing

```sh
cargo test --locked -p truffledata-toml
bazel test //toml/... //tape/tests:jvm //tools/release:toml_consumer
bazel test //toml/tests:native_test //tools/release:toml_native_test
bazel test --config=asan-rust //toml/native:test //toml/native:kernel_test
```

Both JVM and Linux Native Image run the pinned
[toml-test](https://github.com/toml-lang/toml-test) 1.1 decoder manifest.
They check typed reads and writer round trips on 218 valid documents and require
502 invalid documents to fail, including byte sequences outside UTF-8.
The binding test starts a fresh JVM to check recovery from missing configuration
and a mismatched ABI. The kernel tests check packet lifetime across calls.

Normal Rust tests replay the checked-in seeds. For a bounded AddressSanitizer
campaign, use the repository's pinned Rust compiler and the same sanitizer
opt-in as CI.

```sh
cargo install --locked --version '=0.13.1' cargo-fuzz
cd toml/native
cargo fetch --locked --manifest-path fuzz/Cargo.toml
mkdir -p fuzz/corpus/document
RUSTC_BOOTSTRAP=1 cargo fuzz run --target "$(rustc --print host-tuple)" \
  --sanitizer address document fuzz/corpus/document fuzz/seeds -- \
  -runs=100000 -seed=1732 -timeout=5 -rss_limit_mb=1024 -max_len=65536
```

The harness checks packet structure, UTF-8, nesting, spans and complete
consumption. It also generates valid escaped strings and checks their decoded
values. The untrusted-input workflow retains the generated corpus, diagnostics
and reproducers. To replay a failure, replace both corpus directories in the
command with the path to the reproducer.
