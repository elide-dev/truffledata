# truffledata-http

Experimental Rust syntax views for HTTP clients and servers. Extract the
signed `.crate` download, run `cargo test --locked` in the extracted
directory and add that directory as a path dependency. For example, if
you extract it into `vendor/truffledata-http`, use

```toml
[dependencies]
truffledata-http = { path = "vendor/truffledata-http" }
```

The first build fetches packages from crates.io and a pinned public Git
revision of `ntex-httparse`. The archive also includes `td_http.h` for C
callers. Use `cargo build --release --locked --no-default-features` to
build static and shared libraries for the C API. Third-party notices
for those libraries are in `LICENSE-http-native`.

## Parse a fragmented request

```rust
use truffledata_http::{Kind, Parser};

fn main() {
    let bytes = b"POST / HTTP/1.1\r\nHost: example.org\r\nContent-Length: 3\r\n\r\nabc";
    let mut parser = Parser::new(Kind::Request);
    assert!(parser.parse(&bytes[..20]).unwrap().is_none());
    let head = parser.parse(bytes).unwrap().unwrap();
    assert_eq!(head.fields().count(), 2);
    assert_eq!(&bytes[head.wire().len()..], b"abc");
}
```

After `Ok(None)`, append more bytes and supply the whole prefix again.
Keep earlier bytes unchanged. Discard the parser on error. The parser
accepts HTTP/1.0 and HTTP/1.1 heads up to 16 KiB and 100 fields. Use
`Kind::Response` for a response. The completed `Head` borrows the input,
preserving field order, repeated names and byte values.

## Reuse a field index

Use `BufferedParser` when the consumer reads the head before the next
parse. It keeps 800 bytes of index space inside the parser, even for
short heads. It allocates no heap storage for fields. The usual `Parser`
keeps four fields inline and lets a head outlive the parser.

```rust
use truffledata_http::{BufferedParser, Kind};

let mut parser = BufferedParser::new(Kind::Response);
let bytes = b"HTTP/1.1 200 OK\r\nX: a\r\n\r\n";
let head = parser.parse(bytes).unwrap().unwrap();
assert_eq!(head.fields().len(), 1);
let saved = head.detach_index();
let next = parser.parse(b"HTTP/1.1 204 No Content\r\n\r\n").unwrap().unwrap();
assert_eq!(next.fields().len(), 0);
assert_eq!(saved.wire(), bytes);
```

To keep a head across parser reuse, choose an index layout based on how
you read it. Both choices continue to borrow the wire. Individual byte
slices obtained from `line()` and `fields()` can outlive either parser.

* `head.detach_index()` copies the populated spans into the usual `Head`.
  Up to four fields fit inline.
* `head.pack_index()` keeps seven bytes per field in a `PackedHead`. Use it
  for many live heads when memory matters more than repeated field reads.
  It allocates for every nonempty index and unpacks offsets on access.
  The owning parser's `Head` can also be packed.

The default `http` feature provides the `Message` trait for borrowed heads,
`http::Request<T>` and `http::Response<T>`. Calling
`http::Request::try_from(&head)` or `http::Response::try_from(&head)`
creates an owned value that can normalize spelling and field order.

`FrameHeader::parse` reads the nine-byte HTTP/2 frame prefix. The transport
must validate framing and handle body lengths, transfer codings,
connection reuse, HPACK, stream state, flow control and all I/O.
