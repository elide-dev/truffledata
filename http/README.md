# Experimental HTTP syntax views

This local prototype uses one Rust parser for both the JVM and Native
Image. It has no socket or transport dependency. No published coordinate
or change of transport defaults is implied. See the
[paired measurements](../benchmarks/results/http-heads-20261228/).

## Ownership and scope

* Create a Rust `Parser` for `Kind::Request` or `Kind::Response`. On
  `Ok(None)`, retain the prefix and append the next bytes. Supply the
  entire growing slice on each call. Previously supplied bytes must stay
  unchanged. Drop the parser on error. A complete `Head` borrows exactly
  the head bytes. Advance by `head.wire().len()`. The transport must
  resolve body framing before parsing a subsequent message.
* The parser caps a head at 16 KiB and 100 fields. It accepts HTTP/1.0
  and HTTP/1.1 with CRLF. Fields are ordered byte views, including
  repeated names and non-UTF8 values. The connection preference alone
  cannot decide whether a socket can be reused.
* With the default `http` feature, use `Message` to inspect a parsed head
  or a typed `http::Request<T>` or `http::Response<T>` without serializing
  it. Use `Request::try_from(&head)` or `Response::try_from(&head)` for
  owned values. Typed URIs and header maps can normalize spelling and
  ordering. Keep the wire view for exact bytes.
* Java `HttpParser.head` accepts a direct or heap ByteBuffer and returns
  immutable snapshots. A direct buffer stays borrowed through the call.
  Heap input is copied. Incomplete input leaves the position unchanged.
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
