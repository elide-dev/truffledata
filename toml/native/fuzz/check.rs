//! Independently consume the native packet as the Java tape builder would.

use super::parse;

fn size(packet: &mut &[u8]) -> usize {
    let (bytes, rest) = packet.split_first_chunk().unwrap();
    *packet = rest;
    u32::from_le_bytes(*bytes) as usize
}

fn span(packet: &mut &[u8], input: &[u8]) {
    let start = size(packet);
    let len = size(packet);
    let _ = &input[start..][..len];
}

fn text<'a>(packet: &mut &'a [u8]) -> &'a str {
    let len = size(packet);
    assert!(len <= 0xff_ffff);
    let (bytes, rest) = packet.split_at(len);
    *packet = rest;
    std::str::from_utf8(bytes).unwrap()
}

fn value(packet: &mut &[u8], input: &[u8], depth: usize) {
    assert!(depth <= 64);
    let tag = *packet.split_off_first().unwrap();
    span(packet, input);
    match tag {
        1..=6 => {
            while packet[0] != 7 {
                if tag <= 4 {
                    assert_eq!(packet.split_off_first(), Some(&8));
                    span(packet, input);
                    text(packet);
                } else if tag == 6 {
                    assert_eq!(packet[0], 1); // Every array-of-tables entry is a table.
                }
                value(packet, input, depth + 1);
            }
            *packet = &packet[1..];
        }
        9 | 14..=17 => {
            text(packet);
        }
        10 | 11 => *packet = &packet[8..],
        12 | 13 => {}
        _ => panic!("unexpected TOML value tag {tag}"),
    }
}

pub(super) fn document(input: &[u8]) -> bool {
    let result = parse(input);
    assert!(result.len() <= 128 * 1024 * 1024);
    let mut packet = result.as_slice();
    if packet[0] == 0 {
        packet = &packet[1..];
        span(&mut packet, input);
        assert!(!std::str::from_utf8(packet).unwrap().is_empty());
        return false;
    }
    std::str::from_utf8(input).unwrap();
    assert_eq!(packet[0], 1);
    value(&mut packet, input, 0);
    assert!(packet.is_empty());
    true
}

// Always exercise a successful parse too. TOML 1.1 \xHH escapes denote Unicode
// code points, even when the original bytes do not form valid UTF-8.
pub(super) fn escaped(input: &[u8]) {
    use std::fmt::Write;

    let mut source = String::from("x=\"");
    let mut expected = String::new();
    for &byte in input.iter().take(64) {
        write!(source, "\\x{byte:02x}").unwrap();
        expected.push(char::from(byte));
    }
    source.push('"');
    let result = parse(source.as_bytes());
    let mut packet = result.as_slice();
    for tag in [1, 8, 9] {
        assert_eq!(packet.split_off_first(), Some(&tag));
        span(&mut packet, source.as_bytes());
        match tag {
            8 => assert_eq!(text(&mut packet), "x"),
            9 => assert_eq!(text(&mut packet), expected),
            _ => {}
        }
    }
    assert_eq!(packet, [7]);
}

#[test]
fn replay() {
    for (seed, valid) in [
        (b"".as_slice(), true),
        (include_bytes!("seeds/catalog"), true),
        (include_bytes!("seeds/values"), true),
        (include_bytes!("seeds/tables"), true),
        (include_bytes!("seeds/duplicate"), false),
        (include_bytes!("seeds/truncated"), false),
        (b"x='\xff'", false),
    ] {
        assert_eq!(document(seed), valid, "{seed:?}");
        escaped(seed);
    }
}
