use super::*;

fn words(values: &[u32]) -> Vec<u8> {
    values.iter().flat_map(|v| v.to_le_bytes()).collect()
}

fn wire(input: &[u8], directory: &[u8]) -> Vec<u8> {
    let n = encode(input, directory, &mut []).unwrap();
    let mut out = vec![0xa5; n + 1];
    assert_eq!(encode(input, directory, &mut out[..n - 1]), Ok(n));
    assert!(out.iter().all(|v| *v == 0xa5));
    assert_eq!(encode(input, directory, &mut out), Ok(n));
    assert_eq!(out.pop(), Some(0xa5));
    out
}

#[test]
fn exact_framing_and_capacity() {
    let directory = words(&[1, 1, BOOL, 0, 0, 0, ABSENT, ABSENT, 0, 1]);
    let mut ipc = wire(&[1], &directory);
    let mut out = [0u8; 40];
    assert_eq!(decode(&ipc, &mut out[..39]), Err(DirectoryTooSmall));
    assert_eq!(decode(&ipc, &mut out), Ok(40));
    assert_eq!(word(&out, 0), 1);
    assert_eq!(word(&out, 20), 0);
    for n in 0..ipc.len() {
        // Closing the stream cleanly without the final EOS marker is permitted.
        assert_eq!(decode(&ipc[..n], &mut out).is_ok(), n == ipc.len() - 8);
    }
    ipc.push(0);
    assert_eq!(decode(&ipc, &mut out), Err(Invalid));
}

#[test]
fn rejects_bad_node_counts_and_buffer_extents() {
    let directory = words(&[2, 1, INT64, 1, 0, 1, 1, ABSENT, 2, 16]);
    let mut data = [0; 18];
    data[0] = b'i';
    data[1] = 1;
    let ipc = wire(&data, &directory);
    let mut remaining = &ipc[..];
    message(&mut remaining).unwrap();
    let (batch, _) = message(&mut remaining).unwrap();
    let batch = batch.header_as_record_batch().unwrap();
    let nodes = position(&ipc, batch.nodes().unwrap().bytes()) as usize;
    let buffers = position(&ipc, batch.buffers().unwrap().bytes()) as usize;
    for (pos, value) in [
        (nodes, 1i64),     // inconsistent row count
        (nodes + 8, 0),    // null count disagrees with bitmap
        (buffers, -8),     // negative validity offset
        (buffers + 16, 0), // values overlap validity
        (buffers + 16, 1), // misalignment
        (buffers + 16, i64::MAX - 7),
        (buffers + 24, 15), // short values
        (buffers + 24, i64::MAX),
    ] {
        let mut bad = ipc.clone();
        bad[pos..pos + 8].copy_from_slice(&value.to_le_bytes());
        assert_eq!(decode(&bad, &mut [0; 40]), Err(Invalid));
    }
}

#[test]
fn sliced_columns_drop_hidden_and_padding_bytes() {
    let mut input = vec![b'v', 0b1111_1101, 255];
    input.extend(words(&[1, 2, 4, 5]));
    input.extend([b'!', b'a', 255, 255, b'z', b'?']);
    input.extend([255; 24]);
    let directory = words(&[
        3, 3, UTF8, 1, 0, 1, 1, 3, 19, 6, BOOL, 1, 0, 1, 1, ABSENT, 2, 1, FLOAT64, 1, 0, 1, 1,
        ABSENT, 25, 24,
    ]);
    let ipc = wire(&input, &directory);
    let mut remaining = ipc.as_slice();
    message(&mut remaining).unwrap();
    let (_, body) = message(&mut remaining).unwrap();
    assert_eq!(&body[..8], &[5, 0, 0, 0, 0, 0, 0, 0]);
    assert_eq!(&body[8..24], words(&[0, 1, 3, 4]));
    assert_eq!(&body[24..32], b"a\0\0z\0\0\0\0");
    assert_eq!(&body[40..48], &[5, 0, 0, 0, 0, 0, 0, 0]);
    assert_eq!(&body[56..64], &[255; 8]);
    assert_eq!(&body[64..72], &[0; 8]);
    assert_eq!(&body[72..80], &[255; 8]);
    let mut checked = [0; 104];
    assert_eq!(decode(&ipc, &mut checked), Ok(104));
    assert_eq!(wire(&ipc, &checked), ipc);
}

#[test]
fn offsets_and_utf8_on_unaligned_spans_and_simd_boundaries() {
    for size in [
        0, 1, 15, 16, 17, 31, 32, 33, 63, 64, 65, 127, 128, 129, 1023,
    ] {
        let mut data = vec![b'a'; size + 1];
        data.extend("🔥".as_bytes());
        let data = &data[1..];
        let n = size as u32;
        let boundaries = words(&[0, n, n + 4]);
        assert_eq!(check_variable(UTF8, &[], &boundaries, data), Ok(()));
        for extra in 1..4 {
            let split = words(&[0, n + extra, n + 4]);
            assert_eq!(check_variable(UTF8, &[], &split, data), Err(Invalid));
            assert_eq!(check_variable(UTF8, &[0], &split, data), Ok(()));
        }
        let mut broken = data.to_vec();
        broken[size + 2] = 255;
        assert_eq!(
            check_variable(UTF8, &[], &boundaries, &broken),
            Err(Invalid)
        );
        assert_eq!(check_variable(UTF8, &[1], &boundaries, &broken), Ok(()));
        let mut offsets = words(&(0..=n + 4).collect::<Vec<_>>());
        assert_eq!(check_variable(BINARY, &[], &offsets, data), Ok(()));
        let ascii = vec![b'a'; data.len()];
        assert_eq!(check_variable(UTF8, &[], &offsets, &ascii), Ok(()));
        offsets[size * 4..][..4].copy_from_slice(&u32::MAX.to_le_bytes());
        assert_eq!(check_variable(BINARY, &[], &offsets, data), Err(Invalid));
        assert_eq!(check_variable(UTF8, &[], &offsets, &ascii), Err(Invalid));
    }
}

#[test]
fn empty_strings_inside_null_payloads_need_no_utf8_boundary() {
    let data = "🔥".as_bytes();
    for split in 1..4 {
        let offsets = words(&[0, split, split, split, 4]);
        // Only the two middle values are empty. Either live outer value would be truncated.
        for bits in 0..16 {
            let expected = if bits & 0b1001 == 0 {
                Ok(())
            } else {
                Err(Invalid)
            };
            assert_eq!(check_variable(UTF8, &[bits], &offsets, data), expected);
        }
    }
}

#[test]
fn repeated_utf8_labels_check_each_prefix_suffix_and_boundary() {
    for width in [
        8, 9, 15, 16, 17, 23, 24, 31, 32, 63, 64, 65, 127, 128, 960, 4096,
    ] {
        let prefix = format!("é{}🔥", "x".repeat(width - 6));
        let max_suffix = if width < 32 { 8 - width % 8 } else { 9 };
        let mut data = vec![255]; // Hidden byte before the slice.
        let mut ends = vec![1, 1]; // Empty first row.
        for row in 1..16 {
            data.extend_from_slice(prefix.as_bytes());
            let suffix = if row == 15 {
                0
            } else {
                (row - 1) % (max_suffix + 1)
            };
            data.resize(data.len() + suffix, b'0');
            ends.push(data.len() as u32);
        }
        let offsets = words(&ends);
        assert!(common_prefix_text(&offsets, &data));
        assert_eq!(check_variable(UTF8, &[], &offsets, &data), Ok(()));
        for row in 1..16 {
            let start = ends[row] as usize;
            let last = ends[row + 1] as usize - 1;
            let mut validity = [255; 2];
            validity[row / 8] &= !(1 << (row % 8));
            for pos in [start, start + width - 1, last] {
                let saved = data[pos];
                data[pos] = 255;
                assert_eq!(check_variable(UTF8, &[], &offsets, &data), Err(Invalid));
                assert_eq!(check_variable(UTF8, &validity, &offsets, &data), Ok(()));
                data[pos] = saved;
            }
        }
        // A different but valid prefix takes the general path.
        data[ends[2] as usize + 2] = b'y';
        assert!(!common_prefix_text(&offsets, &data));
        assert_eq!(check_variable(UTF8, &[], &offsets, &data), Ok(()));
        data[ends[2] as usize + 2] = b'x';
        for end in [ends[3] - 2, ends[2] - 1, u32::MAX] {
            ends[3] = end;
            assert_eq!(
                check_variable(UTF8, &[], &words(&ends), &data),
                Err(Invalid)
            );
        }
    }
}

#[test]
fn counts_only_logical_bitmap_bits() {
    let bytes = (0..257).map(|i| (i * 173) as u8).collect::<Vec<_>>();
    for rows in 0usize..=bytes.len() * 8 {
        let bits = &bytes[..rows.div_ceil(8)];
        let expected = (0..rows).filter(|&i| !valid(bits, i)).count();
        assert_eq!(null_count(bits, rows), expected);
    }
}

#[test]
fn directory_limits_and_source_validation() {
    for (rows, columns) in [(MAX_ROWS as u32 + 1, 0), (0, MAX_COLUMNS as u32 + 1)] {
        assert_eq!(encode(&[], &words(&[rows, columns]), &mut []), Err(Limit));
    }
    let directory = words(&[2, 1, BOOL, 0, 0, 1, 1, ABSENT, 2, 1]);
    let input = [b'v', 3, 1];
    assert_eq!(encode(&[b'v', 1, 1], &directory, &mut []), Err(Invalid));
    assert_eq!(encode(&[255, 3, 1], &directory, &mut []), Err(Invalid));
    for (index, value) in [
        (0, 9),
        (1, 0),
        (2, 0),
        (3, 2),
        (4, 4),
        (5, 65536),
        (6, 3),
        (7, 0),
        (8, 3),
        (9, 2),
    ] {
        let mut invalid = directory.clone();
        invalid[index * 4..][..4].copy_from_slice(&(value as u32).to_le_bytes());
        assert!(encode(&input, &invalid, &mut []).is_err());
    }
}

#[test]
fn empty_variable_columns_have_one_offset() {
    // Arrow Java and PyArrow emit a zero offset even with no rows. Keep this
    // invariant on the directory too, including when the body is re-encoded.
    for kind in [UTF8, BINARY] {
        let directory = words(&[0, 1, kind, 1, 0, 0, ABSENT, 0, 4, 0]);
        let mut ipc = wire(&[0; 4], &directory);
        let mut out = [0; 40];
        assert_eq!(decode(&ipc, &mut out), Ok(40));
        assert_eq!(word(&ipc, word(&out, 28) as usize), 0);
        assert_eq!(wire(&ipc, &out), ipc);

        let mut remaining = ipc.as_slice();
        message(&mut remaining).unwrap();
        let (batch, _) = message(&mut remaining).unwrap();
        let buffers = batch.header_as_record_batch().unwrap().buffers().unwrap();
        let length = position(&ipc, buffers.bytes()) as usize + 16 + 8;
        ipc[length..length + 8].fill(0);
        assert_eq!(decode(&ipc, &mut out), Err(Invalid));
    }
}
