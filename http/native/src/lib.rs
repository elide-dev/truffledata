//! Experimental syntax views. The transport owns buffering, message framing,
//! connection policy, HPACK, stream state and all I/O.
use ntex_httparse::{
    Header, HeadersStatus, Request, Response, State, Status, parse_headers_with_state,
};
use std::{mem::MaybeUninit, ops::Range};

pub const MAX_BYTES: usize = 16 * 1024;
pub const MAX_FIELDS: usize = 100;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Error {
    Syntax,
    Limit,
    Shrunk,
}
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Kind {
    Request,
    Response,
}
type Span = Range<u32>;
#[derive(Debug, PartialEq, Eq)]
enum Start {
    Request(Span, Span),
    Response(u16, Span),
}

#[derive(Debug, PartialEq, Eq)]
pub enum Line<'a> {
    Request { method: &'a [u8], target: &'a [u8] },
    Response { status: u16, reason: &'a [u8] },
}

#[derive(Debug, PartialEq, Eq)]
pub struct Head<'a> {
    bytes: &'a [u8],
    minor: u8,
    start: Start,
    fields: smallvec::SmallVec<[(Span, Span); 2]>,
    keep_alive: bool,
}
impl<'a> Head<'a> {
    pub fn wire(&self) -> &'a [u8] {
        self.bytes
    }
    pub fn minor(&self) -> u8 {
        self.minor
    }
    /// Version and Connection preference only. Body framing may still require close.
    pub fn keep_alive(&self) -> bool {
        self.keep_alive
    }
    pub fn line(&self) -> Line<'a> {
        match &self.start {
            Start::Request(m, t) => Line::Request {
                method: view(self.bytes, m),
                target: view(self.bytes, t),
            },
            Start::Response(s, r) => Line::Response {
                status: *s,
                reason: view(self.bytes, r),
            },
        }
    }
    pub fn fields(&self) -> impl ExactSizeIterator<Item = (&'a [u8], &'a [u8])> + '_ {
        self.fields
            .iter()
            .map(|(n, v)| (view(self.bytes, n), view(self.bytes, v)))
    }
}
fn view<'a>(b: &'a [u8], r: &Span) -> &'a [u8] {
    &b[r.start as usize..r.end as usize]
}
fn span(base: usize, r: ntex_httparse::SlicePos) -> Span {
    (base + r.start) as u32..(base + r.end) as u32
}

/// Supply the entire growing, immutable prefix of one message on each call.
/// Discard the parser on error. A completed parser resets for the next head.
pub struct Parser {
    kind: Kind,
    request: Request,
    response: Response,
    state: State,
    field: Header,
    seen: usize,
    base: usize,
    start: Option<Start>,
    minor: u8,
    fields: smallvec::SmallVec<[(Span, Span); 2]>,
    close: bool,
    keep: bool,
}
impl Parser {
    #[inline]
    pub fn new(kind: Kind) -> Self {
        Self {
            kind,
            request: Request::default(),
            response: Response::default(),
            state: State::default(),
            field: Header::default(),
            seen: 0,
            base: 0,
            start: None,
            minor: 0,
            fields: Default::default(),
            close: false,
            keep: false,
        }
    }
    #[inline(always)]
    pub fn parse<'a>(&mut self, input: &'a [u8]) -> Result<Option<Head<'a>>, Error> {
        if input.len() < self.seen {
            return Err(Error::Shrunk);
        }
        let b = &input[..input.len().min(MAX_BYTES)];
        self.seen = b.len();
        if self.base == 0 {
            let result = match self.kind {
                Kind::Request => self.request.parse_with_state(b, &mut self.state),
                Kind::Response => self.response.parse_with_state(b, &mut self.state),
            }
            .map_err(|_| Error::Syntax)?;
            let Status::Complete(n) = result else {
                return partial(b);
            };
            if n < 2 || !b[..n].ends_with(b"\r\n") || b.starts_with(b"\n") || b.starts_with(b"\r") {
                return Err(Error::Syntax);
            }
            let line = &b[..n - 2];
            self.start = Some(match self.kind {
                Kind::Request => {
                    self.minor = self.request.version;
                    if !(line.ends_with(b" HTTP/1.0") || line.ends_with(b" HTTP/1.1")) {
                        return Err(Error::Syntax);
                    }
                    Start::Request(span(0, self.request.method), span(0, self.request.path))
                }
                Kind::Response => {
                    self.minor = self.response.version;
                    if !(line.starts_with(b"HTTP/1.0 ") || line.starts_with(b"HTTP/1.1 "))
                        || line.get(9) == Some(&b' ')
                        || self.response.code < 100
                    {
                        return Err(Error::Syntax);
                    }
                    // Preserve the original reason, including non-UTF8 bytes.
                    let reason = if line.len() > 12 {
                        13..line.len() as u32
                    } else {
                        0..0
                    };
                    Start::Response(self.response.code, reason)
                }
            });
            self.base = n;
            self.state = State::default();
        }
        let mut slots = [MaybeUninit::uninit(); MAX_FIELDS + 1];
        let block = parse_headers_with_state(
            &b[self.base..],
            &mut slots,
            &mut self.field,
            &mut self.state,
        )
        .map_err(|_| Error::Syntax)?;
        if self.fields.len() + block.headers.len() > MAX_FIELDS
            || block.status == HeadersStatus::Full
        {
            return Err(Error::Limit);
        }
        self.fields.reserve(block.headers.len());
        for h in block.headers {
            let name = span(self.base, h.name);
            let value = if h.value.start == h.value.end {
                name.end + 1..name.end + 1
            } else {
                span(self.base, h.value)
            };
            if !b[..name.start as usize].ends_with(b"\r\n") {
                return Err(Error::Syntax);
            }
            if view(b, &name).eq_ignore_ascii_case(b"connection") {
                for token in view(b, &value).split(|&x| x == b',') {
                    self.close |= token.trim_ascii().eq_ignore_ascii_case(b"close");
                    self.keep |= token.trim_ascii().eq_ignore_ascii_case(b"keep-alive");
                }
            }
            self.fields.push((name, value));
        }
        self.base += block.consumed;
        if block.status != HeadersStatus::Complete {
            return partial(b);
        }
        let bytes = &b[..self.base];
        if !bytes.ends_with(b"\r\n\r\n") {
            return Err(Error::Syntax);
        }
        let head = Head {
            bytes,
            minor: self.minor,
            start: self.start.take().ok_or(Error::Syntax)?,
            fields: std::mem::take(&mut self.fields),
            keep_alive: !self.close && (self.minor != 0 || self.keep),
        };
        *self = Self::new(self.kind);
        Ok(Some(head))
    }
}
fn partial(b: &[u8]) -> Result<Option<Head<'_>>, Error> {
    if b.len() == MAX_BYTES {
        Err(Error::Limit)
    } else {
        Ok(None)
    }
}

/// HTTP/2 frame prefix. No payload or connection-level validation is implied.
#[derive(Debug, PartialEq, Eq)]
pub struct FrameHeader {
    pub length: u32,
    pub kind: u8,
    pub flags: u8,
    pub stream: u32,
}
impl FrameHeader {
    pub fn parse(b: &[u8]) -> Option<Self> {
        let &[a, b, c, kind, flags, d, e, f, g] = b.first_chunk::<9>()?;
        Some(Self {
            length: u32::from_be_bytes([0, a, b, c]),
            kind,
            flags,
            stream: u32::from_be_bytes([d, e, f, g]) & 0x7fff_ffff,
        })
    }
    pub fn plain_data(&self) -> bool {
        self.kind == 0 && self.flags & !1 == 0 && self.stream != 0
    }
}

#[cfg(feature = "http")]
mod types;
#[cfg(feature = "http")]
pub use types::{ConversionError, Message};
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn every_split() {
        for (kind, msg) in [
            (
                Kind::Request,
                b"GET /q?a=b HTTP/1.1\r\nHost: localhost\r\nX: \r\nX: y\r\n\r\n".as_slice(),
            ),
            (
                Kind::Response,
                b"HTTP/1.1 404 Not Found\r\nSet-Cookie: a\r\nSet-Cookie: b\r\n\r\n",
            ),
        ] {
            let reference = Parser::new(kind).parse(msg).unwrap().unwrap();
            for i in 0..msg.len() {
                let mut p = Parser::new(kind);
                assert_eq!(p.parse(&msg[..i]), Ok(None));
                assert_eq!(p.parse(msg).unwrap().unwrap(), reference);
            }
        }
    }
    #[test]
    fn framing_boundary() {
        let wire = b"HTTP/1.0 200 OK\r\nConnection: keep-alive\r\n\r\nbody";
        let h = Parser::new(Kind::Response).parse(wire).unwrap().unwrap();
        assert!(h.keep_alive());
        assert_eq!(&wire[h.wire().len()..], b"body");
        assert_eq!(
            h.line(),
            Line::Response {
                status: 200,
                reason: b"OK"
            }
        );
        for b in [
            b"GET / HTTP/1.1\n\n".as_slice(),
            b"GET / HTTP/1.1\r\nHost: x\nX: y\r\n\r\n",
            b"GET / HTTP/1.1\r\nHost: x\r\n\n",
        ] {
            assert!(Parser::new(Kind::Request).parse(b).is_err());
        }
        assert_eq!(
            Parser::new(Kind::Request).parse(&vec![b'A'; MAX_BYTES]),
            Err(Error::Limit)
        );
        for count in [100, 101] {
            let msg = format!("GET / HTTP/1.1\r\n{}\r\n", "X: a\r\n".repeat(count));
            assert_eq!(
                Parser::new(Kind::Request).parse(msg.as_bytes()).is_ok(),
                count == 100
            );
        }
    }
    #[test]
    fn frame() {
        assert_eq!(FrameHeader::parse(&[0; 8]), None);
        let h = FrameHeader::parse(&[0, 1, 0, 0, 1, 128, 0, 0, 3]).unwrap();
        assert_eq!(h.length, 256);
        assert_eq!(h.stream, 3);
        assert!(h.plain_data());
    }
    #[cfg(feature = "http")]
    #[test]
    fn owned() {
        let msg = b"GET /path HTTP/1.1\r\nX: 1\r\nX: 2\r\n\r\n";
        let h = Parser::new(Kind::Request).parse(msg).unwrap().unwrap();
        let r = http::Request::try_from(&h).unwrap();
        assert_eq!(r.uri(), "/path");
        assert_eq!(r.headers().get_all("x").iter().count(), 2);
        assert!(http::Response::try_from(&h).is_err());
        let msg = b"HTTP/1.1 302 Found\r\nLocation: /\r\n\r\n";
        let h = Parser::new(Kind::Response).parse(msg).unwrap().unwrap();
        assert_eq!(http::Response::try_from(&h).unwrap().status(), 302);
    }
}
pub mod ffi;
