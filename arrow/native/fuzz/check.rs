//! Independently read the byte ranges published to Java and compare logical values.

use super::{decode, encode, encode_batch};

const MAX_DIRECTORY: usize = 8 + 256 * 32;
const ABSENT: usize = u32::MAX as usize;

fn word(bytes: &[u8], i: usize) -> usize {
    u32::from_le_bytes(bytes[4 * i..][..4].try_into().unwrap()) as usize
}

fn bit(bytes: &[u8], i: usize) -> bool {
    bytes[i / 8] & (1 << (i % 8)) != 0
}

#[derive(PartialEq)]
struct Column<'a> {
    name: &'a str,
    kind: usize,
    nullable: bool,
    values: Vec<Option<&'a [u8]>>,
}

// Keep floating-point bits (including NaNs and signed zero). A null has no logical payload.
fn read<'a>(input: &'a [u8], directory: &[u8], encoded: bool) -> Vec<Column<'a>> {
    let rows = word(directory, 0);
    let fields = word(directory, 1);
    assert_eq!(directory.len(), 8 + fields * 32);
    let mut columns = Vec::with_capacity(fields);
    for field in directory[8..].as_chunks::<32>().0 {
        let kind = word(field, 0);
        let nullable = word(field, 1);
        assert!(nullable <= 1);
        let name = std::str::from_utf8(&input[word(field, 2)..][..word(field, 3)]).unwrap();
        let validity = word(field, 4);
        let offsets = word(field, 5);
        let data = &input[word(field, 6)..][..word(field, 7)];
        match kind {
            1 | 2 => assert_eq!(data.len(), rows * 8),
            3 => assert_eq!(data.len(), rows.div_ceil(8)),
            4 | 5 => assert!(word(&input[offsets..], 0) <= data.len()),
            _ => panic!("unknown Arrow column kind {kind}"),
        }
        let mut values = Vec::with_capacity(rows);
        for i in 0..rows {
            let valid = validity == ABSENT || bit(&input[validity..], i);
            assert!(valid || nullable == 1);
            let bytes: &[u8] = match kind {
                1 | 2 => &data[8 * i..][..8],
                3 if bit(data, i) => &[1],
                3 => &[0],
                _ => {
                    let offsets = &input[offsets..];
                    let bytes = &data[word(offsets, i)..word(offsets, i + 1)];
                    if valid && kind == 4 {
                        std::str::from_utf8(bytes).unwrap();
                    }
                    bytes
                }
            };
            if encoded && !valid {
                assert!(
                    bytes.iter().all(|&b| b == 0),
                    "serialized a hidden null value"
                );
            }
            values.push(valid.then_some(bytes));
        }
        columns.push(Column {
            name,
            kind,
            nullable: nullable == 1,
            values,
        });
    }
    columns
}

fn round_trip(input: &[u8], directory: &[u8], size: usize, decoded_input: bool) {
    // The production limits are much larger than the per-input oracle budget.
    if size > 1024 * 1024 || word(directory, 0) * word(directory, 1) > 65536 {
        return;
    }
    let expected = read(input, directory, false);
    let mut wire = vec![0xa5; size];
    assert_eq!(encode(input, directory, &mut wire[..size - 1]), Ok(size));
    assert!(wire.iter().all(|&b| b == 0xa5));
    assert_eq!(encode(input, directory, &mut wire), Ok(size));
    let mut decoded = [0u8; MAX_DIRECTORY];
    let n = decode(&wire, &mut decoded).unwrap();
    assert_eq!(word(directory, 0), word(&decoded, 0));
    assert!(read(&wire, &decoded[..n], true) == expected);
    let mut retained = vec![0xa5; size];
    let (source, layout) = if decoded_input {
        (input, directory)
    } else {
        (&wire[..], &decoded[..n])
    };
    assert_eq!(encode_batch(source, layout, &mut retained), Ok(size));
    assert_eq!(retained, wire);
}

pub(super) fn ipc(input: &[u8]) -> bool {
    let mut directory = [0u8; MAX_DIRECTORY];
    let Ok(n) = decode(input, &mut directory) else {
        return false;
    };
    assert_eq!(n, 8 + 32 * word(&directory, 1));
    let directory = &directory[..n];
    let size = encode(input, directory, &mut []).unwrap();
    round_trip(input, directory, size, true);
    true
}

// Always enter the successful encoder, even for non-IPC inputs. Build a nullable binary
// column with variable offsets into arbitrary bytes, then mutate its caller-supplied directory.
pub(super) fn columns(input: &[u8]) {
    let data = &input[..input.len().min(65536)];
    let rows = data.len().min(64);
    let mut packed = vec![b'b'];
    packed.extend(data.iter().take(rows.div_ceil(8)));
    let offsets = packed.len();
    for i in 0..=rows {
        let offset = i * data.len() / rows.max(1);
        packed.extend_from_slice(&(offset as u32).to_le_bytes());
    }
    let start = packed.len();
    packed.extend_from_slice(data);
    let mut directory = Vec::new();
    for word in [rows, 1, 5, 1, 0, 1, 1, offsets, start, data.len()] {
        directory.extend_from_slice(&(word as u32).to_le_bytes());
    }
    let size = encode(&packed, &directory, &mut []).unwrap();
    round_trip(&packed, &directory, size, false);
    if let [index, mask, ..] = data {
        let position = usize::from(*index) % directory.len();
        directory[position] ^= mask;
        if let Ok(size) = encode(&packed, &directory, &mut []) {
            round_trip(&packed, &directory, size, false);
        }
    }
}

// Reach the shared-prefix UTF-8 validator even when random IPC inputs fail framing.
// Mutate both the offset table and values, then check live rows independently.
pub(super) fn labels(input: &[u8]) {
    let [selector, suffix, lo, hi, edits @ ..] = input else {
        return;
    };
    const ROWS: usize = 16;
    const START: usize = 3 + 4 * (ROWS + 1);
    let width = match selector {
        255 => 4096,
        254 => 960,
        _ => 8 + usize::from(*selector),
    };
    let choices = if width < 32 { 9 - width % 8 } else { 10 };
    let mut packed = Vec::with_capacity(START + ROWS * (width + choices));
    packed.extend([b's', *lo, *hi]);
    packed.resize(START, 0);
    for row in 0..ROWS {
        packed.resize(packed.len() + width - 4, b'x');
        packed.extend_from_slice("🔥".as_bytes());
        packed.resize(packed.len() + row * usize::from(*suffix) % choices, b'0');
        let end = (packed.len() - START) as u32;
        packed[3 + 4 * (row + 1)..][..4].copy_from_slice(&end.to_le_bytes());
    }
    for edit in edits.as_chunks::<3>().0.iter().take(4) {
        let at = usize::from(u16::from_le_bytes([edit[0], edit[1]])) % (packed.len() - 3);
        packed[3 + at] ^= edit[2];
    }
    let data = &packed[START..];
    let offsets = &packed[3..START];
    let valid = (0..ROWS).all(|row| {
        data.get(word(offsets, row)..word(offsets, row + 1))
            .is_some_and(|s| !bit(&packed[1..3], row) || std::str::from_utf8(s).is_ok())
    });
    let mut directory = Vec::new();
    for word in [ROWS, 1, 4, 1, 0, 1, 1, 3, START, data.len()] {
        directory.extend_from_slice(&(word as u32).to_le_bytes());
    }
    assert_eq!(encode(&packed, &directory, &mut []).is_ok(), valid);
}

#[test]
fn replay() {
    // Independent PyArrow 27.0.0 IPC stream writer, one record batch per seed.
    let mixed = include_bytes!("seeds/mixed");
    for (input, accepted) in [
        (mixed.as_slice(), true),
        (include_bytes!("seeds/empty").as_slice(), true),
        (include_bytes!("seeds/text").as_slice(), true),
        (include_bytes!("seeds/nested").as_slice(), false),
        (&mixed[..mixed.len() - 9], false),
        (&[][..], false),
    ] {
        assert_eq!(ipc(input), accepted);
        columns(input);
        labels(input);
    }
    labels(&[0, 1, 255, 255]);
    labels(&[255, 1, 255, 255, 68, 0, 255]); // Invalid byte in row zero.
    labels(&[255, 1, 254, 255, 68, 0, 255]); // Same byte in a null.
    labels(&[8, 1, 0, 0, 7, 0, 255]); // Invalid offset between nulls.
    labels(&[9, 1, 255, 255, 4, 0, 255]);
    // Linux arm64: live row 2 is empty at byte 23, inside a character split across nulls.
    labels(&[0, 1, 4, 0, 12, 0, 12, 0, 16, 0, 8, 0, 6, 0, 255]);
    labels(&[255, 7, 255, 255]);
    columns(&[4, 1]); // Mutation selects a zero-column directory with trailing bytes.
    let mut directory = [0u8; MAX_DIRECTORY];
    let n = decode(mixed, &mut directory).unwrap();
    let cols = read(mixed, &directory[..n], false);
    assert_eq!(cols.len(), 5);
    assert_eq!(cols[0].values[3], Some(i64::MIN.to_le_bytes().as_slice()));
    assert_eq!(cols[1].values[0], Some((-0.0f64).to_le_bytes().as_slice()));
    assert_eq!(
        cols[2].values,
        [Some(&[1][..]), None, Some(&[0][..]), Some(&[1][..])]
    );
    assert_eq!(cols[3].values[2], Some("a🔥b".as_bytes()));
    assert_eq!(cols[4].values[0], Some(&[255][..]));
}
