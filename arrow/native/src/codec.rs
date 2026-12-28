//! A schema and one uncompressed record batch in the Arrow IPC V5 stream format.
//! A directory contains two little-endian u32s (rows, columns), then eight u32s
//! per column (kind, nullable, name start and length, validity start, offsets
//! start, data start and length). Starts are relative to the supplied byte slice.
//! ABSENT represents an omitted validity bitmap or a fixed-width offsets slot.
use crate::r#gen::{Message as ipc, Schema as fb};

mod encode;
pub use encode::{encode, encode_batch};
#[cfg(test)]
mod tests;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Error {
    Invalid,
    Unsupported,
    Limit,
    DirectoryTooSmall,
}

use Error::*;

pub const MAX_ROWS: usize = 1 << 24;
pub const MAX_COLUMNS: usize = 256;
pub const MAX_INPUT: usize = 256 << 20;
pub const MAX_NAME: usize = u16::MAX as usize;
pub const DIRECTORY_STRIDE: usize = 8 * 4;
const ABSENT: u32 = u32::MAX;
const EOS: [u8; 8] = [255, 255, 255, 255, 0, 0, 0, 0];

pub const INT64: u32 = 1;
pub const FLOAT64: u32 = 2;
pub const BOOL: u32 = 3;
pub const UTF8: u32 = 4;
pub const BINARY: u32 = 5;

fn check_size(rows: usize, columns: usize) -> Result<usize, Error> {
    if rows > MAX_ROWS || columns > MAX_COLUMNS {
        return Err(Limit);
    }
    Ok(8 + columns * DIRECTORY_STRIDE)
}

fn word(bytes: &[u8], at: usize) -> u32 {
    // Only called with checked, whole-word spans.
    u32::from_le_bytes(bytes[at..at + 4].try_into().unwrap())
}

fn message<'a>(bytes: &mut &'a [u8]) -> Result<(ipc::Message<'a>, &'a [u8]), Error> {
    let (prefix, rest) = bytes.split_at_checked(8).ok_or(Invalid)?;
    let size = word(prefix, 4) as usize;
    if word(prefix, 0) != u32::MAX || !size.is_multiple_of(8) || size == 0 {
        return Err(Invalid);
    }
    let (metadata, rest) = rest.split_at_checked(size).ok_or(Invalid)?;
    // Bound the work done by the generated verifier before traversing any
    // user-supplied tables, including unsupported nested and dictionary types.
    let opts = flatbuffers::VerifierOptions {
        max_depth: 8,
        max_tables: 1024,
        max_apparent_size: 64 << 20,
        ..Default::default()
    };
    let header = ipc::root_as_message_with_opts(&opts, metadata).map_err(|_| Invalid)?;
    if header.version() != fb::MetadataVersion::V5
        || header.custom_metadata().is_some_and(|m| !m.is_empty())
    {
        return Err(Unsupported);
    }
    let length = usize::try_from(header.bodyLength()).map_err(|_| Invalid)?;
    if !length.is_multiple_of(8) {
        return Err(Invalid);
    }
    let (body, rest) = rest.split_at_checked(length).ok_or(Invalid)?;
    *bytes = rest;
    Ok((header, body))
}

fn field_kind(field: fb::Field<'_>) -> Result<u32, Error> {
    if field.dictionary().is_some()
        || field.children().is_some_and(|c| !c.is_empty())
        || field.custom_metadata().is_some_and(|m| !m.is_empty())
    {
        return Err(Unsupported);
    }
    match field.type_type() {
        fb::Type::Int
            if field
                .type_as_int()
                .is_some_and(|v| v.is_signed() && v.bitWidth() == 64) =>
        {
            Ok(INT64)
        }
        fb::Type::FloatingPoint
            if field
                .type_as_floating_point()
                .is_some_and(|v| v.precision() == fb::Precision::DOUBLE) =>
        {
            Ok(FLOAT64)
        }
        fb::Type::Bool if field.type_as_bool().is_some() => Ok(BOOL),
        fb::Type::Utf8 if field.type_as_utf_8().is_some() => Ok(UTF8),
        fb::Type::Binary if field.type_as_binary().is_some() => Ok(BINARY),
        _ => Err(Unsupported),
    }
}

fn bitmap_mask(rows: usize) -> u8 {
    u8::MAX >> (rows.wrapping_neg() & 7)
}

fn null_count(validity: &[u8], rows: usize) -> usize {
    if validity.is_empty() {
        return 0;
    }
    let (last, prefix) = validity.split_last().unwrap();
    let (words, tail) = prefix.as_chunks::<8>();
    let full: u32 = words
        .iter()
        .map(|&w| u64::from_le_bytes(w).count_ones())
        .sum();
    let rest: u32 = tail.iter().map(|v| v.count_ones()).sum();
    rows - (full + rest + (last & bitmap_mask(rows)).count_ones()) as usize
}

fn valid(validity: &[u8], row: usize) -> bool {
    validity.is_empty() || validity[row / 8] & (1 << (row % 8)) != 0
}

fn offset(offsets: &[u8], row: usize) -> usize {
    word(offsets, row * 4) as usize
}

// An exact prefix ending at the final multibyte character is common in label,
// URL and localized path columns. Every remaining byte must be ASCII. On
// diversity or a null carrying other bytes, fall back to general validation.
fn common_prefix_text(offsets: &[u8], data: &[u8]) -> bool {
    let first = offset(offsets, 0);
    let ends = &offsets.as_chunks::<4>().0[1..];
    let Some(end) = ends
        .iter()
        .take(16)
        .map(|&w| u32::from_le_bytes(w) as usize)
        .find(|&v| v != first)
    else {
        return false;
    };
    let Some(example) = data.get(first..end) else {
        return false;
    };
    if example.len() < 8 || example.len() > 4096 {
        return false;
    }
    let Some(last) = example.iter().rposition(|v| !v.is_ascii()) else {
        return false;
    };
    let prefix = &example[..=last];
    // Empty rows take no space. Probe the next bytes before accumulating a
    // column-wide comparison on long, unrelated strings of the same width.
    if prefix.len() >= 64 && !data[end..].starts_with(prefix) {
        return false;
    }
    if prefix.len() < 8 || simdutf8::basic::from_utf8(prefix).is_err() {
        return false;
    }
    match prefix.len() {
        8..=15 => short_labels::<8>(prefix, data, first, ends),
        16..=23 => short_labels::<16>(prefix, data, first, ends),
        24..=31 => short_labels::<24>(prefix, data, first, ends),
        _ => long_labels(prefix, data, first, ends),
    }
}

// Keep independent comparisons in flight across the full column. LLVM
// can use vector XOR/OR over 64-byte groups even on unaligned slices.
fn long_labels(prefix: &[u8], data: &[u8], mut prev: usize, ends: &[[u8; 4]]) -> bool {
    let (blocks, tail) = prefix.as_chunks::<64>();
    let mut diff = [0u8; 64];
    for &w in ends {
        let end = u32::from_le_bytes(w) as usize;
        if end == prev {
            continue;
        }
        let Some(value) = data.get(prev..end) else {
            return false;
        };
        let Some((head, suffix)) = value.split_at_checked(prefix.len()) else {
            return false;
        };
        let (candidate, rest) = head.as_chunks::<64>();
        if !tail.is_empty() && tail != rest {
            return false;
        }
        for (u, v) in blocks.iter().zip(candidate) {
            for i in 0..64 {
                diff[i] |= u[i] ^ v[i];
            }
        }
        if suffix.len() < 8 {
            let bits = u64::from_le_bytes(*value.last_chunk().unwrap());
            let mask = !(u64::MAX >> (suffix.len() * 8));
            if bits & mask & 0x8080_8080_8080_8080 != 0 {
                return false;
            }
        } else if !suffix.is_ascii() {
            return false;
        }
        prev = end;
    }
    diff == [0; 64]
}

// Compare whole words in the short-label case. Only borrow inside the checked
// data slice. The mask ignores bytes past the end of this row.
fn short_labels<const N: usize>(
    prefix: &[u8],
    data: &[u8],
    mut prev: usize,
    ends: &[[u8; 4]],
) -> bool {
    let head = prefix.first_chunk::<N>().unwrap();
    let tail_len = prefix.len() - N;
    let mut tail = [0; 8];
    tail[..tail_len].copy_from_slice(&prefix[N..]);
    let reference = u64::from_le_bytes(tail);
    let keep = (1u64 << (8 * tail_len)) - 1;
    // First tail_len bytes must match exactly. In each subsequent byte
    // through the end of this row, only the ASCII high bit matters.
    let masks: [u64; 9] =
        std::array::from_fn(|n| keep | (0x8080_8080_8080_8080u128 >> ((8 - n) * 8)) as u64);

    for &w in ends {
        let end = u32::from_le_bytes(w) as usize;
        if end == prev {
            continue;
        }
        let width = end.wrapping_sub(prev);
        if !(prefix.len()..=N + 8).contains(&width) {
            return false;
        }
        let Some(chunk) = data.get(prev..prev + N + 8) else {
            let Some(v) = data.get(prev..end) else {
                return false;
            };
            if !v.strip_prefix(prefix).is_some_and(|s| s.is_ascii()) {
                return false;
            }
            prev = end;
            continue;
        };
        let bits = u64::from_le_bytes(*chunk.last_chunk().unwrap());
        if (chunk.first_chunk::<N>().unwrap() != head)
            | (((bits ^ reference) & masks[width - N]) != 0)
        {
            return false;
        }
        prev = end;
    }
    true
}

// Both the IPC reader and column writer check variable-size columns here.
// Nonnegative i32 offsets follow from monotonic u32 offsets bounded by MAX_INPUT.
fn check_variable(kind: u32, validity: &[u8], offsets: &[u8], data: &[u8]) -> Result<(), Error> {
    let first = offset(offsets, 0);
    let last = word(offsets, offsets.len() - 4) as usize;
    let used = data.get(first..last).ok_or(Invalid)?;
    let words = offsets.as_chunks::<4>().0;
    // Every byte of ASCII is a code point boundary. Avoid a second,
    // data-dependent read per row when the whole column is ASCII.
    if kind == BINARY || used.is_ascii() {
        // A reduction over adjacent pairs lets LLVM check independent lanes.
        // The last offset is already bounded, so monotonicity proves the rest.
        let mut decreasing = false;
        for (&a, &b) in words.iter().zip(&words[1..]) {
            decreasing |= u32::from_le_bytes(a) > u32::from_le_bytes(b);
        }
        return if decreasing { Err(Invalid) } else { Ok(()) };
    }
    if words.len() > 8 && common_prefix_text(offsets, data) {
        return Ok(());
    }
    // simdutf8 dispatches over the contiguous span. Boundaries still need to
    // be checked individually, or adjacent strings could split one codepoint.
    // A null may contain arbitrary bytes, so fall back to checking only live
    // strings in that case.
    let text = simdutf8::basic::from_utf8(used);
    let mut prev = first;
    for (row, bytes) in words[1..].iter().enumerate() {
        let end = u32::from_le_bytes(*bytes) as usize;
        if end < prev || end > last {
            return Err(Invalid);
        }
        match text {
            Ok(s) if !s.is_char_boundary(end - first) => {
                // Only nonempty live values need character boundaries. An empty
                // value can start and end inside bytes held by adjacent nulls.
                if (prev != end && valid(validity, row))
                    || (row + 2 < words.len()
                        && end != offset(offsets, row + 2)
                        && valid(validity, row + 1))
                {
                    return Err(Invalid);
                }
            }
            Err(_) if valid(validity, row) => {
                std::str::from_utf8(&data[prev..end]).map_err(|_| Invalid)?;
            }
            _ => {}
        }
        prev = end;
    }
    Ok(())
}

fn position(input: &[u8], span: &[u8]) -> u32 {
    // Only a subslice of input is passed here, including for zero-byte spans.
    (span.as_ptr().addr() - input.as_ptr().addr()) as u32
}

/// Validate the entire stream before exposing the directory. On success the
/// caller owns the first returned number of directory bytes. On failure the
/// directory contents are unspecified and must be discarded.
pub fn decode(input: &[u8], directory: &mut [u8]) -> Result<usize, Error> {
    if input.len() > MAX_INPUT {
        return Err(Limit);
    }
    let mut rest = input;
    let (header, empty) = message(&mut rest)?;
    let schema = header.header_as_schema().ok_or(Invalid)?;
    if !empty.is_empty() {
        return Err(Invalid);
    }
    if schema.endianness() != fb::Endianness::Little
        || schema.features().is_some_and(|v| !v.is_empty())
        || schema.custom_metadata().is_some_and(|m| !m.is_empty())
    {
        return Err(Unsupported);
    }
    let fields = schema.fields().ok_or(Invalid)?;
    let (header, body) = message(&mut rest)?;
    let batch = header.header_as_record_batch().ok_or(Unsupported)?;
    if !(rest.is_empty() || rest == EOS) {
        return Err(Invalid);
    }
    if batch.compression().is_some() || batch.variadicBufferCounts().is_some_and(|c| !c.is_empty())
    {
        return Err(Unsupported);
    }
    let rows = usize::try_from(batch.length()).map_err(|_| Invalid)?;
    let size = check_size(rows, fields.len())?;
    let dir = directory.get_mut(..size).ok_or(DirectoryTooSmall)?;
    let nodes = batch.nodes().ok_or(Invalid)?;
    if nodes.len() != fields.len() {
        return Err(Invalid);
    }
    let mut buffers = batch.buffers().ok_or(Invalid)?.iter();
    let mut previous_end = 0;
    let mut next = || {
        let buffer = buffers.next().ok_or(Invalid)?;
        let start = usize::try_from(buffer.offset()).map_err(|_| Invalid)?;
        let length = usize::try_from(buffer.length()).map_err(|_| Invalid)?;
        if !start.is_multiple_of(8) || start < previous_end {
            return Err(Invalid);
        }
        let end = start.checked_add(length).ok_or(Invalid)?;
        previous_end = end;
        body.get(start..end).ok_or(Invalid)
    };

    for ((field, node), words) in fields
        .iter()
        .zip(nodes.iter())
        .zip(dir[8..].as_chunks_mut::<DIRECTORY_STRIDE>().0)
    {
        let kind = field_kind(field)?;
        let name = field.name().ok_or(Invalid)?;
        if name.len() > MAX_NAME {
            return Err(Limit);
        }
        if node.length() != batch.length() {
            return Err(Invalid);
        }
        let bits = next()?;
        let validity = if bits.is_empty() {
            bits
        } else {
            bits.get(..rows.div_ceil(8)).ok_or(Invalid)?
        };
        let nulls = null_count(validity, rows);
        if node.null_count() != nulls as i64 || (!field.nullable() && nulls != 0) {
            return Err(Invalid);
        }
        let (offsets, data) = if matches!(kind, UTF8 | BINARY) {
            let offsets = next()?.get(..(rows + 1) * 4).ok_or(Invalid)?;
            let data = next()?;
            check_variable(kind, validity, offsets, data)?;
            (position(input, offsets), data)
        } else {
            let len = if kind == BOOL {
                rows.div_ceil(8)
            } else {
                rows * 8
            };
            (ABSENT, next()?.get(..len).ok_or(Invalid)?)
        };
        let entry = [
            kind,
            u32::from(field.nullable()),
            position(input, name.as_bytes()),
            name.len() as u32,
            if nulls == 0 {
                ABSENT
            } else {
                position(input, validity)
            },
            offsets,
            position(input, data),
            data.len() as u32,
        ];
        for (dst, value) in words.as_chunks_mut::<4>().0.iter_mut().zip(entry) {
            dst.copy_from_slice(&value.to_le_bytes());
        }
    }

    if buffers.next().is_some() {
        return Err(Invalid);
    }
    dir[..4].copy_from_slice(&(rows as u32).to_le_bytes());
    dir[4..8].copy_from_slice(&(fields.len() as u32).to_le_bytes());
    Ok(size)
}
