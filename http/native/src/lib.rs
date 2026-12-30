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
// Each offset is bounded by the capped prefix, including a one-past-end
// offset. Four inline fields cost the same 32 bytes as two pairs of u32 ranges.
const _: () = assert!(MAX_BYTES < u16::MAX as usize);
type Span = Range<u16>;
type Field = (Span, Span);
type OwnedIndex = smallvec::SmallVec<[Field; 4]>;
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

/// The exact wire bytes and an ordered index of field names and values.
/// [`Parser`] returns an independently owned index. [`BufferedParser`] lends one.
#[derive(Debug, PartialEq, Eq)]
pub struct Head<'a, F = OwnedIndex> {
    bytes: &'a [u8],
    minor: u8,
    start: Start,
    fields: F,
    keep_alive: bool,
}

/// A head that borrows its index for `'p` and its wire bytes for `'a`.
pub type BufferedHead<'a, 'p> = Head<'a, &'p [Field]>;

impl<'a> BufferedHead<'a, '_> {
    /// Copy just the populated index, so this head can outlive its parser.
    /// The wire bytes remain borrowed from the original input.
    pub fn detach_index(self) -> Head<'a> {
        let mut fields = OwnedIndex::with_capacity(self.fields.len());
        fields.extend(self.fields.iter().cloned());
        self.with_fields(fields)
    }
}

impl<'a, F> Head<'a, F> {
    fn with_fields<T>(self, fields: T) -> Head<'a, T> {
        Head {
            bytes: self.bytes,
            minor: self.minor,
            start: self.start,
            fields,
            keep_alive: self.keep_alive,
        }
    }
}
/// Read-only, ordered pairs of name and value offsets into a head's wire bytes.
pub trait FieldIndex {
    fn spans(&self) -> impl ExactSizeIterator<Item = (Range<u16>, Range<u16>)> + '_;
}
impl FieldIndex for OwnedIndex {
    fn spans(&self) -> impl ExactSizeIterator<Item = Field> + '_ {
        self.iter().cloned()
    }
}
impl FieldIndex for &[Field] {
    fn spans(&self) -> impl ExactSizeIterator<Item = Field> + '_ {
        self.iter().cloned()
    }
}

/// A retained index with seven bytes per field, allocated at completion.
#[derive(Debug, PartialEq, Eq)]
pub struct PackedIndex(Box<[[u8; 7]]>);

pub type PackedHead<'a> = Head<'a, PackedIndex>;

// Even the last value ends before the terminating CRLF. A head may
// consume all 16 KiB, but each field endpoint fits in 14 bits.
const _: () = assert!(MAX_BYTES <= 1 << 14);
impl PackedIndex {
    fn pack((name, value): Field) -> [u8; 7] {
        debug_assert!(name.start <= name.end && name.end < value.start);
        debug_assert!(value.start <= value.end && (value.end as usize) < MAX_BYTES);
        let word = u64::from(name.start)
            | (u64::from(name.end) << 14)
            | (u64::from(value.start) << 28)
            | (u64::from(value.end) << 42);
        let [a, b, c, d, e, f, g, _] = word.to_le_bytes();
        [a, b, c, d, e, f, g]
    }
}

impl FieldIndex for PackedIndex {
    fn spans(&self) -> impl ExactSizeIterator<Item = Field> + '_ {
        self.0.iter().map(|&[a, b, c, d, e, f, g]| {
            let word = u64::from_le_bytes([a, b, c, d, e, f, g, 0]);
            let at = |shift: u8| ((word >> shift) & 0x3fff) as u16;
            (at(0)..at(14), at(28)..at(42))
        })
    }
}

impl<'a, F: FieldIndex> Head<'a, F> {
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
            .spans()
            .map(|(n, v)| (view(self.bytes, &n), view(self.bytes, &v)))
    }

    /// Retain the populated index in one compact allocation. The wire remains
    /// borrowed. Unlike [`BufferedHead::detach_index`], even short nonempty
    /// heads allocate and each field read unpacks four offsets.
    pub fn pack_index(self) -> PackedHead<'a> {
        let fields = self.fields.spans().map(PackedIndex::pack).collect();
        self.with_fields(PackedIndex(fields))
    }
}
fn view<'a>(b: &'a [u8], r: &Span) -> &'a [u8] {
    &b[r.start as usize..r.end as usize]
}
fn span(base: usize, r: ntex_httparse::SlicePos) -> Span {
    (base + r.start) as u16..(base + r.end) as u16
}

/// Supply the entire growing, immutable prefix of one message on each call.
/// Discard the parser on error. A completed parser resets for the next head.
pub struct Parser {
    decoder: Decoder,
    fields: OwnedIndex,
}
impl Parser {
    #[inline]
    pub fn new(kind: Kind) -> Self {
        Self {
            decoder: Decoder::new(kind),
            fields: Default::default(),
        }
    }

    #[inline(always)]
    pub fn parse<'a>(&mut self, input: &'a [u8]) -> Result<Option<Head<'a>>, Error> {
        let Some(h) = self.decoder.parse(input, &mut self.fields)? else {
            return Ok(None);
        };
        Ok(Some(h.with_fields(std::mem::take(&mut self.fields))))
    }
}

/// Incremental parser for callers that consume the index before the next parse.
/// Each parser stores up to 100 pairs of spans (800 bytes) in place, without
/// allocating on the heap. Use [`Parser`] for independently owned indexes.
pub struct BufferedParser {
    decoder: Decoder,
    fields: Buffer,
}

struct Buffer {
    slots: [MaybeUninit<Field>; MAX_FIELDS],
    len: usize,
}

impl BufferedParser {
    #[inline]
    pub fn new(kind: Kind) -> Self {
        Self {
            decoder: Decoder::new(kind),
            fields: Buffer {
                slots: [const { MaybeUninit::uninit() }; MAX_FIELDS],
                len: 0,
            },
        }
    }

    /// Use the same growing prefix and error rules as [`Parser`]. The returned
    /// head borrows this parser's index. Field bytes borrow only the input.
    ///
    /// ```compile_fail
    /// use truffledata_http::{BufferedParser, Kind};
    /// let mut parser = BufferedParser::new(Kind::Request);
    /// let bytes = b"GET / HTTP/1.1\r\n\r\n";
    /// let head = parser.parse(bytes).unwrap().unwrap();
    /// let _ = parser.parse(bytes);
    /// assert_eq!(head.fields().len(), 0);
    /// ```
    #[inline(always)]
    pub fn parse<'a>(&mut self, input: &'a [u8]) -> Result<Option<BufferedHead<'a, '_>>, Error> {
        let Some(h) = self.decoder.parse(input, &mut self.fields)? else {
            return Ok(None);
        };
        let len = std::mem::take(&mut self.fields.len);
        // SAFETY: Buffer::push writes each slot before advancing len. The
        // returned borrow prevents a new parse from overwriting these spans.
        let fields = unsafe { self.fields.slots[..len].assume_init_ref() };
        Ok(Some(h.with_fields(fields)))
    }
}

trait Index {
    fn len(&self) -> usize;
    fn reserve_block(&mut self, _count: usize, _complete: bool) {}
    fn push(&mut self, pair: Field);
}
impl Index for Buffer {
    fn len(&self) -> usize {
        self.len
    }
    fn push(&mut self, pair: Field) {
        self.slots[self.len].write(pair);
        self.len += 1;
    }
}
impl Index for OwnedIndex {
    fn len(&self) -> usize {
        self.len()
    }
    fn reserve_block(&mut self, count: usize, complete: bool) {
        if count > self.capacity() {
            // Spill only once for a growing prefix.
            self.grow(if complete { count } else { MAX_FIELDS });
        }
    }
    fn push(&mut self, pair: Field) {
        self.push(pair);
    }
}

struct Decoder {
    kind: Kind,
    request: Request,
    response: Response,
    state: State,
    field: Header,
    seen: usize,
    base: usize,
    start: Option<Start>,
    minor: u8,
    close: bool,
    keep: bool,
}
impl Decoder {
    #[inline]
    fn new(kind: Kind) -> Self {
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
            close: false,
            keep: false,
        }
    }
    #[inline(always)]
    fn parse<'a>(
        &mut self,
        input: &'a [u8],
        fields: &mut impl Index,
    ) -> Result<Option<Head<'a, ()>>, Error> {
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
                        13..line.len() as u16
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
        if block.status == HeadersStatus::Partial && block.headers.is_empty() {
            // No complete field to index. The header state resumes in this slice.
            debug_assert_eq!(block.consumed, 0);
            return partial(b);
        }
        let count = fields.len() + block.headers.len();
        if count > MAX_FIELDS || block.status == HeadersStatus::Full {
            return Err(Error::Limit);
        }
        fields.reserve_block(count, block.status == HeadersStatus::Complete);
        for h in block.headers {
            let name_len = h.name.end - h.name.start;
            let start = self.base + h.name.start;
            if !b[..start].ends_with(b"\r\n") {
                return Err(Error::Syntax);
            }
            let name = span(self.base, h.name);
            let value = if h.value.start == h.value.end {
                name.end + 1..name.end + 1
            } else {
                span(self.base, h.value)
            };
            // Check the original length before slicing the name. Only HTTP/1.0
            // needs an explicit keep-alive token, and close always wins.
            if name_len == b"connection".len() && view(b, &name).eq_ignore_ascii_case(b"connection")
            {
                for token in view(b, &value).split(|&x| x == b',') {
                    let token = token.trim_ascii();
                    self.close |= token.eq_ignore_ascii_case(b"close");
                    self.keep |= self.minor == 0 && token.eq_ignore_ascii_case(b"keep-alive");
                }
            }
            fields.push((name, value));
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
            fields: (),
            keep_alive: !self.close && (self.minor != 0 || self.keep),
        };
        *self = Self::new(self.kind);
        Ok(Some(head))
    }
}
fn partial(b: &[u8]) -> Result<Option<Head<'_, ()>>, Error> {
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
                b"HTTP/1.1 404 Not Found\r\nSet-Cookie: a\r\nSet-Cookie: b\r\nX: 1\r\nY: 2\r\nZ: 3\r\n\r\n",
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
    fn inline_fields_and_reset() {
        let mut parser = Parser::new(Kind::Response);
        for count in [4, 5, 4] {
            let msg = format!("HTTP/1.1 200 OK\r\n{}\r\n", "X: a\r\n".repeat(count));
            let head = parser.parse(msg.as_bytes()).unwrap().unwrap();
            assert_eq!(head.fields().len(), count);
            assert!(
                head.fields()
                    .all(|(name, value)| name == b"X" && value == b"a")
            );
            assert_eq!(head.fields.spilled(), count > 4);
            assert_eq!(head.fields.capacity(), count.max(4));
        }
    }
    #[test]
    fn fragmented_fields_spill_once_and_reset() {
        let mut parser = Parser::new(Kind::Response);
        let mut wire = b"HTTP/1.1 200 OK\r\n".to_vec();
        for count in 1..=MAX_FIELDS {
            wire.extend_from_slice(b"X: a\r\n");
            assert_eq!(parser.parse(&wire), Ok(None));
            assert_eq!(parser.fields.len(), count);
            assert_eq!(
                parser.fields.capacity(),
                if count <= 4 { 4 } else { MAX_FIELDS }
            );
        }
        wire.extend_from_slice(b"\r\n");
        let head = parser.parse(&wire).unwrap().unwrap();
        assert_eq!(head.fields().len(), MAX_FIELDS);
        assert!(head.fields().all(|(n, v)| n == b"X" && v == b"a"));
        assert_eq!(parser.fields.capacity(), 4);
        wire.truncate(wire.len() - 2);
        assert_eq!(parser.parse(&wire), Ok(None));
        wire.extend_from_slice(b"X: b\r\n\r\n");
        assert_eq!(parser.parse(&wire), Err(Error::Limit));
    }
    #[test]
    fn buffered_head_reuses_slots_and_detaches_exactly() {
        let mut parser = BufferedParser::new(Kind::Response);
        let mut wire = b"HTTP/1.0 200 \xff\r\nConnection: Keep-Alive\r\n".to_vec();
        for i in 1..MAX_FIELDS {
            wire.extend_from_slice(format!("X: {i}\r\n").as_bytes());
        }
        wire.extend_from_slice(b"\r\n");
        for end in 0..wire.len() {
            assert_eq!(parser.parse(&wire[..end]), Ok(None));
        }
        let head = parser.parse(&wire).unwrap().unwrap();
        assert!(head.keep_alive());
        let (name, value) = head.fields().last().unwrap();
        let full = head.detach_index();
        let short = b"HTTP/1.0 404\r\nX:\r\n\r\nbody";
        let head = parser.parse(short).unwrap().unwrap();
        assert!(!head.keep_alive());
        assert_eq!(head.wire().len(), short.len() - 4);
        assert_eq!(head.fields().len(), 1);
        assert!(!head.detach_index().fields.spilled());
        // Byte slices and a detached index remain usable after parser reuse.
        assert_eq!(name, b"X");
        assert_eq!(value, b"99");
        assert_eq!(
            full,
            Parser::new(Kind::Response).parse(&wire).unwrap().unwrap()
        );
        assert_eq!(full.fields.capacity(), MAX_FIELDS);
        for count in [65, 5, 0, 4, 16] {
            let bytes = format!("HTTP/1.1 200 OK\r\n{}\r\n", "Y: q\r\n".repeat(count));
            let b = bytes.as_bytes();
            for end in (0..b.len()).step_by(8) {
                assert_eq!(parser.parse(&b[..end]), Ok(None));
            }
            let h = parser.parse(b).unwrap().unwrap().detach_index();
            assert_eq!(h.fields.capacity(), count.max(4));
            assert_eq!(h, Parser::new(Kind::Response).parse(b).unwrap().unwrap());
        }
    }

    #[test]
    fn buffered_prefix_and_limits() {
        let mut parser = BufferedParser::new(Kind::Request);
        let valid = b"GET / HTTP/1.1\r\nHost: x\r\nX: a\r\nX:\r\nConnection: close\r\n\r\n";
        let expected = Parser::new(Kind::Request).parse(valid).unwrap().unwrap();
        for split in 0..valid.len() {
            assert_eq!(parser.parse(&valid[..split]), Ok(None));
            let h = parser.parse(valid).unwrap().unwrap();
            #[cfg(feature = "http")]
            assert_eq!(
                http::Request::try_from(&h)
                    .unwrap()
                    .headers()
                    .get_all("x")
                    .iter()
                    .count(),
                2
            );
            assert_eq!(h.detach_index(), expected);
        }
        assert_eq!(parser.parse(&valid[..20]), Ok(None));
        assert_eq!(parser.parse(&valid[..19]), Err(Error::Shrunk));
        for wire in [
            b"GET / HTTP/1.1\r\nX: a\nY: b\r\n\r\n".to_vec(),
            b"GET / HTTP/1.1\r\nX: a\r\n\n".to_vec(),
            vec![b'A'; MAX_BYTES],
            format!(
                "GET / HTTP/1.1\r\n{}\r\n",
                "X: a\r\n".repeat(MAX_FIELDS + 1)
            )
            .into_bytes(),
        ] {
            let expected = Parser::new(Kind::Request).parse(&wire).unwrap_err();
            let mut parser = BufferedParser::new(Kind::Request);
            let error = (0..=wire.len()).find_map(|end| parser.parse(&wire[..end]).err());
            assert_eq!(error, Some(expected));
        }
    }

    #[test]
    fn packed_index_preserves_exact_offsets() {
        // Cover every 14-bit endpoint and cross each byte boundary of the packed word.
        for n in 1..MAX_BYTES as u16 {
            let field = (n - 1..n - 1, n..n);
            let index = PackedIndex(Box::new([PackedIndex::pack(field.clone())]));
            assert_eq!(index.spans().next().unwrap(), field);
        }
        let mut wire =
            b"HTTP/1.0 206 A\xff\r\nX:\r\nX: \t\xff \t\r\nConnection: Keep-Alive\r\nLong: "
                .to_vec();
        wire.resize(MAX_BYTES - 4, b'a');
        wire.extend_from_slice(b"\r\n\r\nbody");
        let expected = Parser::new(Kind::Response).parse(&wire).unwrap().unwrap();
        let mut parser = BufferedParser::new(Kind::Response);
        for end in (0..MAX_BYTES).step_by(32) {
            assert_eq!(parser.parse(&wire[..end]), Ok(None));
        }
        let packed = parser.parse(&wire).unwrap().unwrap().pack_index();
        assert!(parser.parse(b"HTTP/1.1 200 OK\r\n\r\n").unwrap().is_some());
        assert_eq!(packed.fields.0.len(), 4);
        assert_eq!(packed.wire().len(), MAX_BYTES);
        assert_eq!(packed.wire().as_ptr(), wire.as_ptr());
        assert_eq!(packed.minor(), expected.minor());
        assert_eq!(packed.line(), expected.line());
        assert!(packed.keep_alive());
        assert!(packed.fields.spans().eq(expected.fields.spans()));
        assert!(packed.fields().eq(expected.fields()));
        assert_eq!(packed, expected.pack_index());
        let empty = parser
            .parse(b"HTTP/1.1 200 OK\r\n\r\n")
            .unwrap()
            .unwrap()
            .pack_index();
        assert_eq!(empty.fields().len(), 0);
        #[cfg(feature = "http")]
        assert_eq!(http::Response::try_from(&empty).unwrap().status(), 200);
    }

    #[test]
    fn index_at_head_limit() {
        let mut wire = b"HTTP/1.1 200 OK\r\nX: ".to_vec();
        wire.resize(MAX_BYTES - b"\r\nY: z\r\n\r\n".len(), b'a');
        wire.extend_from_slice(b"\r\nY: z\r\n\r\nbody");
        let mut words = [0u32; 16];
        // SAFETY: Both arrays are live and disjoint for the lengths passed.
        let n = unsafe {
            ffi::td_http_index_v1(
                wire.as_ptr(),
                wire.len() as u32,
                1,
                words.as_mut_ptr(),
                words.len() as u32,
            )
        };
        let end = MAX_BYTES as u32;
        assert_eq!(n, MAX_BYTES as i32);
        assert_eq!(&words[..8], &[1, 1, 200, 0, 0, 13, 15, 2]);
        assert_eq!(&words[8..12], &[17, 18, 20, end - 10]);
        assert_eq!(&words[12..], &[end - 8, end - 7, end - 5, end - 4]);
    }
    #[test]
    fn connection_precedence_across_splits() {
        for (minor, fields, keep) in [
            (0, "Connection: Keep-Alive\r\n", true),
            (0, "Connection: close\r\nConnection: keep-alive\r\n", false),
            (0, "ConnectioN: upgrade, Keep-Alive, CLOSE\r\n", false),
            (1, "Connection: upgrade,\tCLOSE, keep-alive\r\n", false),
            (1, "Connection: keep-alive\r\nConnection: close\r\n", false),
            (1, "ConnectionX: close\r\nXonnection: close\r\n", true),
        ] {
            let wire = format!("GET / HTTP/1.{minor}\r\n{fields}\r\n");
            let mut parser = Parser::new(Kind::Request);
            for split in 0..wire.len() {
                assert_eq!(parser.parse(&wire.as_bytes()[..split]), Ok(None));
                let head = parser.parse(wire.as_bytes()).unwrap().unwrap();
                assert_eq!(head.keep_alive(), keep, "{fields} split at {split}");
                assert_eq!(head.fields().len(), fields.lines().count());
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
