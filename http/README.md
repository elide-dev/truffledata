# Experimental HTTP syntax views

The JDK 25 adapter and Rust crate use the same Rust parser. The caller
retains the socket, buffering, and all protocol policy. See the
[paired measurements](../benchmarks/results/http-heads-20261228/).

## Install

Use the [Maven repositories and BOM](../README.md#choose-an-artifact).
Add `implementation("dev.elide:truffledata-http")` and resolve the
[matching native attachment](../docs/PUBLISHING.md#prebuilt-natives).
For example, Gradle can resolve the Linux x86-64 shared library as
`dev.elide:truffledata-http:1.0.0:linux-x86_64@so`. Applications select
the library explicitly. No socket provider, gRPC, or Truffle runtime is required.

On the JVM, run with `--enable-native-access=ALL-UNNAMED` for classpath
applications and keep the library arena alive during parsing.

```java
try (var arena = Arena.ofConfined()) {
  var parser = HttpParser.load(Path.of(args[0]), arena);
  var head = parser.head(bytes, HttpParser.Kind.REQUEST);
  head.ifPresent(request -> System.out.println(request.line()));
}
```

For Native Image, save the platform's static archive as
`libtruffledata_http.a`, pass its directory with `-H:CLibraryPath=<dir>`,
and call `HttpParser.linked()` at run time. Both entry points check the
native ABI version. C embedders can resolve the `native` classifier
with extension `h` for the [header](native/td_http.h).

For Rust, download the signed
[truffledata-http crate](https://github.com/elide-dev/truffledata/releases/download/v1.0.0/truffledata-http-1.0.0.crate),
verify the release checksum, and extract it with `tar -xzf`. Follow the
[Cargo instructions and examples](native/README.md) for path dependencies,
incremental parsing and typed requests and responses.

## Ownership and scope

* Create a Rust `Parser` for `Kind::Request` or `Kind::Response`. On
  `Ok(None)`, retain the prefix and append the next bytes. Supply the
  entire growing slice on each call. Previously supplied bytes must stay
  unchanged. Drop the parser on error. A complete `Head` borrows exactly
  the head bytes. Advance by `head.wire().len()`. The transport must
  resolve body framing before parsing a subsequent message.
* Both parsers cap a head at 16 KiB and 100 fields. `Parser` keeps up to
  four name and value pairs inline using 16-bit offsets. `BufferedParser`
  reserves 800 bytes in place and lends the populated spans. Call
  `detach_index()` to keep a head across reuse, or `pack_index()` to retain
  many heads at seven bytes per field plus a per-head cost. The C adapter
  uses the buffered parser and still returns 32-bit words. Both accept HTTP/1.0
  and HTTP/1.1 with CRLF. Fields are ordered byte views, including
  repeated names and non-UTF8 values. The connection preference alone
  cannot decide whether a socket can be reused.
* With the default `http` feature, use `Message` to inspect a parsed head
  or a typed `http::Request<T>` or `http::Response<T>` without serializing
  it. Use `Request::try_from(&head)` or `Response::try_from(&head)` for
  owned values. Typed URIs and header maps can normalize spelling and
  ordering. Keep the wire view for exact bytes.
* Java `HttpParser.head` accepts a direct or heap ByteBuffer and returns
  immutable snapshots. FFM borrows direct buffers for the call and copies
  heap input. Static Native Image copies a bounded prefix into confined
  storage to keep raw pointers valid even if another thread closes the input. Incomplete input leaves the position unchanged.
  The one-shot Java path retries the whole prefix. Prefer Rust-side
  incremental assembly for fragmented traffic. `HttpHead.from` accepts
  JDK requests and responses. `headers()` groups values for the JDK.
  ISO-8859-1 preserves one byte per character in the wire snapshot.
* `FrameHeader::parse` and Java `frame` peek at nine bytes of HTTP/2
  framing. Header block decoding, frame validation, body lengths,
  transfer codings, request routing, stream state, flow control,
  timeouts and trailers remain with the transport. Never forward a
  message based on a syntax parse alone.

## Check locally

Use GraalVM 25 and the repository Rust toolchain. Run `http/test.sh`
to check Cargo, JVM FFM and static Native Image. The
[untrusted-input workflow](../.github/workflows/security.yml) runs the
same request, response, frame and ABI fuzz target under ASan on Linux
x86-64 and arm64. To replay locally with cargo-fuzz installed:

```sh
cd http/native
mkdir -p fuzz/corpus/heads
RUSTC_BOOTSTRAP=1 cargo fuzz run --target "$(rustc --print host-tuple)" \
  --sanitizer address heads fuzz/corpus/heads fuzz/seeds -- -max_total_time=90
```
