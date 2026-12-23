//! TOML 1.1 documents for TruffleData's compact tape builder.
//!
//! A TOML table can be populated by nonadjacent dotted keys and headers. Emit the
//! resolved document in depth-first order so each container occupies one contiguous
//! subtree. The packet owns all decoded scalars and only uses offsets into input.
#![forbid(unsafe_code)]

use std::collections::HashMap;
use std::ops::Range;
use toml_edit::{Document, Item, Table, TableLike, Value};
use toml_parser::Source;
use toml_parser::lexer::{Token, TokenKind};
use toml_parser::parser::{Event, EventKind, RecursionGuard, parse_document};

pub const MAX_INPUT: usize = 16 * 1024 * 1024;
pub const MAX_OUTPUT: usize = 128 * 1024 * 1024;
pub const MAX_TOKENS: usize = 512 * 1024;
pub const MAX_DEPTH: usize = 64;

// Each tag except End is followed by the source byte offset and length (two
// little-endian u32s). Scalar payloads are either 64 bits or length-prefixed UTF-8.
#[repr(u8)]
#[derive(Clone, Copy)]
pub enum Tag {
    Error = 0,
    Table = 1,
    Implicit = 2,
    Dotted = 3,
    Inline = 4,
    Array = 5,
    Tables = 6,
    End = 7,
    Key = 8,
    String = 9,
    Integer = 10,
    Float = 11,
    False = 12,
    True = 13,
    Date = 14,
    Time = 15,
    DateTime = 16,
    OffsetDateTime = 17,
}

struct Error {
    span: Range<usize>,
    message: String,
}

impl Error {
    fn new(span: Range<usize>, message: impl Into<String>) -> Self {
        Self {
            span,
            message: message.into(),
        }
    }

    fn depth(span: Range<usize>) -> Self {
        Self::new(span, "TOML nesting limit exceeded")
    }
}

/// On failure a single Error record replaces the entire document. Its message
/// extends to the packet end. No caller-owned bytes survive the call.
pub fn parse(input: &[u8]) -> Vec<u8> {
    match decode(input) {
        Ok(bytes) => bytes,
        Err(error) => {
            let mut out = vec![Tag::Error as u8];
            write_span(&mut out, error.span);
            out.extend_from_slice(error.message.as_bytes());
            out
        }
    }
}

fn decode(input: &[u8]) -> Result<Vec<u8>, Error> {
    if input.len() > MAX_INPUT {
        return Err(Error::new(0..0, "TOML input exceeds 16 MiB"));
    }
    let text = std::str::from_utf8(input).map_err(|e| {
        let i = e.valid_up_to();
        Error::new(
            i..e.error_len().map_or(input.len(), |n| i + n),
            "Invalid UTF-8",
        )
    })?;
    let source = Source::new(text);
    // Bound the parser's token/event allocations, including on punctuation-dense
    // input. The physical limits for arrays and dotted keys in toml_edit are
    // independent. Check their combined depth before constructing the tree,
    // because even dropping a tree of nested dotted inline tables is recursive.
    let mut lexer = source.lex();
    let tokens: Vec<_> = lexer.by_ref().take(MAX_TOKENS).collect();
    if let Some(token) = lexer.next() {
        let span = token.span();
        return Err(Error::new(
            span.start()..span.end(),
            "TOML token limit exceeded",
        ));
    }
    if tokens.len() > MAX_DEPTH {
        walk_keys(&tokens, |_| {})?;
    }
    let doc = Document::parse(text).map_err(|error| {
        let span = error.span().unwrap_or_default();
        let message = error.message();
        if (message == "duplicate key" || message.starts_with("cannot extend value"))
            && let Some(detail) = conflict(source, &tokens, span.start)
        {
            return Error::new(span, detail);
        }
        Error::new(span, message)
    })?;
    let mut packet = Packet {
        input,
        bytes: Vec::new(),
        first_keys: HashMap::new(),
    };
    if tokens.iter().any(|t| t.kind() == TokenKind::Dot) {
        packet.headers(doc.as_table(), &tokens, 0)?;
    }
    drop(tokens);
    packet.table(doc.as_table(), 0)?;
    Ok(packet.bytes)
}

// Retain only the header and open containers. A newline inside an inline table
// or array is whitespace, not a new top-level assignment.
fn walk_keys(tokens: &[Token], mut key: impl FnMut(&[Event])) -> Result<(), Error> {
    use EventKind::*;
    let mut path = Vec::new();
    let mut header = 0;
    let mut scopes = Vec::new();
    let mut arrays = 0usize;
    let mut limit = None;
    let mut receiver = |event: Event| {
        if limit.is_some() {
            return;
        }
        match event.kind() {
            StdTableOpen | ArrayTableOpen => path.clear(),
            StdTableClose | ArrayTableClose => header = path.len(),
            SimpleKey => {
                path.push(event);
                key(&path);
            }
            ArrayOpen | InlineTableOpen => {
                scopes.push((path.len(), arrays));
                // Each element adds a level. An inline table's fields will
                // already contribute their own key components.
                if event.kind() == ArrayOpen {
                    arrays += 1;
                }
            }
            ArrayClose | InlineTableClose => {
                let (base, parent_arrays) = scopes.pop().unwrap_or((header, 0));
                path.truncate(base);
                arrays = parent_arrays;
            }
            ValueSep => path.truncate(scopes.last().map_or(header, |s| s.0)),
            Newline if scopes.is_empty() => path.truncate(header),
            _ => {}
        }
        // Empty arrays contain no deeper node. Their own depth is one less
        // than the depth at which a possible element would be written.
        let depth = match event.kind() {
            ArrayOpen => path.len() + arrays - 1,
            SimpleKey | InlineTableOpen | Scalar => path.len() + arrays,
            _ => return,
        };
        if depth > MAX_DEPTH || scopes.len() > MAX_DEPTH {
            let span = event.span();
            limit = Some(crate::Error::depth(span.start()..span.end()));
        }
    };
    let mut guard = RecursionGuard::new(&mut receiver, MAX_DEPTH as u32);
    parse_document(tokens, &mut guard, &mut ());
    limit.map_or(Ok(()), Err)
}

// toml_edit exposes just the second declaration's span. On conflicts,
// recover the previous one from parser events. Decode keys with the parser itself so
// bare, escaped, quoted and literal spellings use identical matching rules.
fn conflict(source: Source<'_>, tokens: &[Token], at: usize) -> Option<String> {
    // Retain the parser's short message for unusually long paths. Decoding
    // and repeating a multi-megabyte key in a diagnostic is counterproductive.
    const MAX_PATH: usize = 1024;
    let decode = |event: &Event| {
        let mut key = String::new();
        if let Some(raw) = source.get(event) {
            raw.decode_key(&mut key, &mut ());
        }
        key
    };
    let width = |event: &Event| event.span().end() - event.span().start();
    let mut wanted = Vec::new();
    walk_keys(tokens, |path| {
        if path.last().is_some_and(|k| k.span().start() == at)
            && path.iter().map(width).sum::<usize>() <= MAX_PATH
        {
            wanted = path.iter().map(decode).collect();
        }
    })
    .ok()?;
    let name = wanted.last()?;
    let mut matches = [false; MAX_DEPTH + 1];
    matches[0] = true;
    let mut previous = None;
    walk_keys(tokens, |path| {
        let n = path.len();
        if n <= wanted.len() {
            let event = &path[n - 1];
            // Even a U+0000 escape consumes at most ten bytes per character.
            matches[n] = matches[n - 1]
                && width(event) <= 10 * MAX_PATH + 2
                && decode(event) == wanted[n - 1];
            if matches[n] && event.span().start() < at {
                let tail = source.input()[event.span().end()..].trim_start_matches([' ', '\t']);
                // A later [a.b] references [a] without redeclaring it. Keep
                // the first occurrence of an implicit prefix until its real
                // declaration, resetting at a new array-of-tables element.
                if n < wanted.len() && tail.starts_with("]]") {
                    previous = None;
                } else if n == wanted.len() && (previous.is_none() || !tail.starts_with('.')) {
                    previous = Some(event.span().start());
                }
            }
        }
    })
    .ok()?;
    let line = |pos| {
        1 + source.input().as_bytes()[..pos]
            .iter()
            .filter(|&&b| b == b'\n')
            .count()
    };
    // Distinguish a quoted literal dot from a nested path and don't send
    // control characters from escaped keys into the caller's logs.
    let display = |k: &String| {
        if k.is_empty() || k.contains(['.', '"', '\\']) || k.contains(char::is_control) {
            format!("{k:?}")
        } else {
            k.clone()
        }
    };
    let name = display(name);
    let path = wanted.iter().map(display).collect::<Vec<_>>().join(".");
    Some(format!(
        "Duplicate key '{name}' ({path}) on line {}, previously declared on line {}",
        line(at),
        line(previous?)
    ))
}

fn write_span(out: &mut Vec<u8>, span: Range<usize>) {
    out.extend_from_slice(&(span.start as u32).to_le_bytes());
    out.extend_from_slice(&(span.len() as u32).to_le_bytes());
}

struct Packet<'a> {
    input: &'a [u8],
    bytes: Vec<u8>,
    first_keys: HashMap<usize, Range<usize>>,
}

impl Packet<'_> {
    // When [a.b] precedes [a], toml_edit removes the implicit parent and
    // inserts the explicit table at its new position. Keep the original key
    // token and order for iteration, but keep [a]'s span on the table value.
    // Only late parents need an entry. Ordinary arrays cannot contain headers.
    fn headers(&mut self, table: &Table, tokens: &[Token], depth: usize) -> Result<usize, Error> {
        if depth > MAX_DEPTH {
            return Err(Error::depth(table.span().unwrap_or_default()));
        }
        let mut first = usize::MAX;
        for (name, item) in table.iter() {
            let child = match item {
                Item::Table(t) => self.headers(t, tokens, depth + 1)?,
                Item::ArrayOfTables(a) => {
                    for t in a.iter() {
                        self.headers(t, tokens, depth + 2)?;
                    }
                    usize::MAX
                }
                _ => continue,
            };
            let Some(key) = table.key(name).and_then(|k| k.span()) else {
                continue;
            };
            if child < key.start {
                // In the earliest child header, the preceding key component
                // is this parent, even for escaped or literal-dot keys.
                let i = tokens.partition_point(|t| t.span().start() < child);
                if let Some(parent) = tokens[..i].iter().rev().take(4).find(|t| {
                    matches!(
                        t.kind(),
                        TokenKind::Atom | TokenKind::BasicString | TokenKind::LiteralString
                    )
                }) {
                    let span = parent.span();
                    self.first_keys.insert(key.start, span.start()..span.end());
                    first = first.min(span.start());
                    continue;
                }
            }
            first = first.min(key.start);
        }
        Ok(first)
    }

    fn record(&mut self, tag: Tag, span: Range<usize>, payload: &[u8]) -> Result<(), Error> {
        let text = matches!(
            tag,
            Tag::Key | Tag::String | Tag::Date | Tag::Time | Tag::DateTime | Tag::OffsetDateTime
        );
        // Reserve room for the open containers' End markers as well.
        if self.bytes.len() + 13 + payload.len() + MAX_DEPTH + 1 > MAX_OUTPUT {
            return Err(Error::new(span, "TOML result exceeds 128 MiB"));
        }
        if text && payload.len() > 0xff_ffff {
            return Err(Error::new(span, "TOML text exceeds tape token limit"));
        }
        self.bytes.push(tag as u8);
        write_span(&mut self.bytes, span);
        if text {
            self.bytes
                .extend_from_slice(&(payload.len() as u32).to_le_bytes());
        }
        self.bytes.extend_from_slice(payload);
        Ok(())
    }

    fn table(&mut self, table: &Table, depth: usize) -> Result<(), Error> {
        let tag = if table.is_dotted() {
            Tag::Dotted
        } else if table.is_implicit() {
            Tag::Implicit
        } else {
            Tag::Table
        };
        self.fields(table, tag, table.span().unwrap_or_default(), depth)
    }

    fn fields(
        &mut self,
        table: &dyn TableLike,
        tag: Tag,
        span: Range<usize>,
        depth: usize,
    ) -> Result<(), Error> {
        if depth > MAX_DEPTH {
            return Err(Error::depth(span));
        }
        self.record(tag, span.clone(), &[])?;
        let location = |packet: &Self, name: &str| {
            let key = table.key(name).and_then(|k| k.span()).unwrap_or_default();
            packet.first_keys.get(&key.start).cloned().unwrap_or(key)
        };
        let mut fields = table.iter();
        if !self.first_keys.is_empty()
            && !table
                .iter()
                .is_sorted_by_key(|(name, _)| location(self, name).start)
        {
            let mut sorted: Vec<_> = fields.collect();
            sorted.sort_by_cached_key(|(name, _)| location(self, name).start);
            fields = Box::new(sorted.into_iter());
        }
        for (name, item) in fields {
            let key = location(self, name);
            self.record(Tag::Key, key, name.as_bytes())?;
            match item {
                Item::Table(table) => self.table(table, depth + 1)?,
                Item::ArrayOfTables(array) => {
                    self.record(Tag::Tables, array.span().unwrap_or_default(), &[])?;
                    for entry in array.iter() {
                        self.table(entry, depth + 2)?;
                    }
                    self.bytes.push(Tag::End as u8);
                }
                Item::Value(value) => self.value(value, depth + 1)?,
                Item::None => return Err(Error::new(span, "Missing TOML value")),
            }
        }
        self.bytes.push(Tag::End as u8);
        Ok(())
    }

    fn value(&mut self, value: &Value, depth: usize) -> Result<(), Error> {
        let span = value.span().unwrap_or_default();
        if depth > MAX_DEPTH {
            return Err(Error::depth(span));
        }
        match value {
            Value::String(s) => self.record(Tag::String, span, s.value().as_bytes()),
            Value::Integer(i) => self.record(Tag::Integer, span, &i.value().to_le_bytes()),
            Value::Float(f) => self.record(Tag::Float, span, &f.value().to_le_bytes()),
            Value::Boolean(b) => {
                self.record(if *b.value() { Tag::True } else { Tag::False }, span, &[])
            }
            Value::Datetime(dt) => {
                let mut d = *dt.value();
                if let Some(time) = d.time.as_mut() {
                    time.second.get_or_insert(0);
                }
                let tag = match (d.date, d.time, d.offset) {
                    (_, _, Some(_)) => Tag::OffsetDateTime,
                    (None, _, _) => Tag::Time,
                    (_, None, _) => Tag::Date,
                    _ => Tag::DateTime,
                };
                let mut text = d.to_string();
                // The parsed minute count collapses RFC 3339's unknown local
                // offset (-00:00) into a known zero offset (+00:00).
                if text.ends_with("+00:00") && self.input[span.clone()].ends_with(b"-00:00") {
                    text.replace_range(text.len() - 6.., "-00:00");
                }
                self.record(tag, span, text.as_bytes())
            }
            Value::Array(array) => {
                self.record(Tag::Array, span, &[])?;
                for item in array.iter() {
                    self.value(item, depth + 1)?;
                }
                self.bytes.push(Tag::End as u8);
                Ok(())
            }
            Value::InlineTable(table) => {
                let tag = if table.is_dotted() {
                    Tag::Dotted
                } else {
                    Tag::Inline
                };
                self.fields(table, tag, span, depth)
            }
        }
    }
}

#[cfg(test)]
#[path = "fuzz/check.rs"]
mod fuzz;

#[cfg(test)]
mod tests {
    use super::*;

    fn error_message(input: &str) -> String {
        let result = parse(input.as_bytes());
        assert_eq!(result[0], 0);
        String::from_utf8(result[9..].to_vec()).unwrap()
    }

    #[test]
    fn duplicate_locations_use_decoded_names() {
        let msg = error_message("[nested]\r\n\"don't\"=1\r\n\"don\\u0027t\"=2");
        assert!(msg.contains("Duplicate key 'don't'"), "{msg}");
        assert!(msg.contains("nested.don't"), "{msg}");
        assert!(
            msg.contains("line 3, previously declared on line 2"),
            "{msg}"
        );
        let msg = error_message("[[data]]\nx=1\n[[data]]\nx=2\nx=3");
        assert!(
            msg.contains("line 5, previously declared on line 4"),
            "{msg}"
        );
        let msg = error_message("[a]\n[a . b]\n[a]");
        assert!(
            msg.contains("line 3, previously declared on line 1"),
            "{msg}"
        );
        let msg = error_message("[[data]]\nx=1\n[[data]]\nx.a=2\nx.b=3\nx=4");
        assert!(
            msg.contains("line 6, previously declared on line 4"),
            "{msg}"
        );
    }

    #[test]
    fn duplicate_details_are_unambiguous_and_bounded() {
        let msg = error_message("a.'b.c'=1\na.\"b.c\"=2");
        assert!(msg.contains(r#"(a."b.c")"#), "{msg}");
        let msg = error_message("\"\\u001b[31m\"=1\n\"\\u001b[31m\"=2");
        assert!(!msg.contains(char::is_control));
        let name = "x".repeat(64 * 1024);
        let msg = error_message(&format!("{name}=1\n{name}=2"));
        assert_eq!(msg, "duplicate key");
    }

    #[test]
    fn late_headers_keep_first_key_order_and_explicit_table_location() {
        // Even when both ancestors become explicit later, each key belongs
        // to the first header. The value points at its own declaration.
        let input = "[[ 'a.b' . c . leaf ]]\n[z]\n[\"a.b\"]\n['a.b'.'c']";
        let packet = parse(input.as_bytes());
        let mut cursor = packet.as_slice();
        let mut next = |tag: Tag, raw: &str, decoded: &str| {
            assert_eq!(cursor[0], tag as u8);
            let at = u32::from_le_bytes(cursor[1..5].try_into().unwrap()) as usize;
            let len = u32::from_le_bytes(cursor[5..9].try_into().unwrap()) as usize;
            assert_eq!(&input[at..at + len], raw);
            cursor = &cursor[9..];
            if !decoded.is_empty() {
                assert_eq!(&cursor[..4], &(decoded.len() as u32).to_le_bytes());
                assert_eq!(&cursor[4..4 + decoded.len()], decoded.as_bytes());
                cursor = &cursor[4 + decoded.len()..];
            }
        };
        next(Tag::Table, "", "");
        next(Tag::Key, "'a.b'", "a.b");
        next(Tag::Table, "[\"a.b\"]", "");
        next(Tag::Key, "c", "c");
        next(Tag::Table, "['a.b'.'c']", "");
        next(Tag::Key, "leaf", "leaf");
        next(Tag::Tables, "[[ 'a.b' . c . leaf ]]", "");
    }

    #[test]
    fn conflicting_keys_keep_their_whole_path() {
        for definition in [
            "b = { c = 1, c.d = 2 }",
            "b = { c.d = 1, c = 2 }",
            "b.c = 1\nb.c.d = 2",
            "[a.b]\nc = 1\n[a.b.c]\nd = 2",
            "[a.b.c]\nd = 1\n[a.b]\nc = 2",
        ] {
            let msg = error_message(&format!("[a]\n{definition}"));
            assert!(msg.contains("a.b.c"), "{definition}: {msg}");
        }
    }

    #[test]
    fn accepts_toml_1_1_inline_tables() {
        assert_eq!(parse(b"a = [{\n x = 1,\n },]")[0], 1);
    }

    #[test]
    fn distinguishes_key_source_and_decoded_value() {
        let mut expected = vec![1, 0, 0, 0, 0, 0, 0, 0, 0];
        expected.extend([8, 0, 0, 0, 0, 5, 0, 0, 0, 3, 0, 0, 0, b'a', b'.', b'b']);
        expected.extend([9, 6, 0, 0, 0, 4, 0, 0, 0, 1, 0, 0, 0, b'\n', 7]);
        assert_eq!(parse(br#""a.b"="\n""#), expected);
    }

    #[test]
    fn exact_values_and_temporal_kinds() {
        let input = "x = [0xff, -inf, false, true, 1999-12-31, 12:00, 1999-12-31 12:00, 1999-12-31 12:00+05:30]";
        let result = parse(input.as_bytes());
        let mut values = &result[9 + 14 + 9..];
        assert_eq!(values[0], 10);
        assert_eq!(&values[9..17], &255i64.to_le_bytes());
        assert_eq!(values[17], 11);
        assert_eq!(&values[26..34], &f64::NEG_INFINITY.to_le_bytes());
        assert_eq!(values[34], 12);
        assert_eq!(values[43], 13);
        values = &values[52..];
        for (kind, text) in [
            (14, "1999-12-31"),
            (15, "12:00:00"),
            (16, "1999-12-31T12:00:00"),
            (17, "1999-12-31T12:00:00+05:30"),
        ] {
            assert_eq!(values[0], kind);
            assert_eq!(&values[9..13], &(text.len() as u32).to_le_bytes());
            assert_eq!(&values[13..13 + text.len()], text.as_bytes());
            values = &values[13 + text.len()..];
        }
        assert_eq!(values, [7, 7]);
    }

    #[test]
    fn unknown_offset_is_distinct_from_known_utc() {
        for offset in ["-00:00", "+00:00", "Z"] {
            let input = format!("x=2024-03-01 12:34{offset}");
            let expected = format!("2024-03-01T12:34:00{offset}");
            let packet = parse(input.as_bytes());
            assert_eq!(&packet[9 + 14 + 13..packet.len() - 1], expected.as_bytes());
        }
    }

    #[test]
    fn invalid_inputs_never_publish_a_partial_document() {
        for source in [
            b"x=1\ny=9223372036854775808".as_slice(),
            b"x=1\ny='\xfe'",
            b"x=1\nx=2",
            b"x=1\ny=null",
        ] {
            let result = parse(source);
            assert_eq!(result[0], 0);
            assert!(result.len() > 9);
        }
    }

    #[test]
    fn limits_cover_dotted_keys_headers_and_combined_depth() {
        for source in [
            format!("x={}0{}", "[".repeat(63), "]".repeat(63)),
            format!("x={} {}", "[".repeat(64), "]".repeat(64)),
            format!("x={}0{}", "{a=".repeat(63), "}".repeat(63)),
            format!("[[a]]\n{}x=0", "b.".repeat(61)),
            format!("[a.b]\nc.d=[{}0{}]", "{x=".repeat(59), "}".repeat(59)),
        ] {
            assert_eq!(parse(source.as_bytes())[0], 1);
        }
        for source in [
            format!("{}x=1", "a.".repeat(10000)),
            format!("[{}x]", "a.".repeat(10000)),
            format!("x={}0{}", "[".repeat(10000), "]".repeat(10000)),
            format!("x={}0{}", "{a.b.c.d.e.f.g.h=".repeat(32), "}".repeat(32)),
            format!("[[a]]\n{}x=0", "b.".repeat(62)),
            format!("[a.b]\nc.d=[{}0{}]", "{x=".repeat(60), "}".repeat(60)),
        ] {
            assert!(error_message(&source).contains("nesting limit"));
        }
        assert_eq!(parse(&vec![b' '; MAX_INPUT + 1])[0], 0);
        assert_eq!(parse(&vec![b'\n'; MAX_TOKENS - 1])[0], 1);
        assert!(error_message(&"\n".repeat(MAX_TOKENS)).contains("token limit"));
    }
}
