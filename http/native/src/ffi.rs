//! Experimental native-order index for JVM consumers. All ranges are half-open
//! offsets into the caller's input. No pointers or leases survive a call.
use super::{BufferedParser, Error, FrameHeader, Kind, MAX_BYTES, Start};

/// ABI version of the native-order HTTP index.
#[unsafe(no_mangle)]
pub extern "C" fn td_http_abi_version() -> u32 {
    1
}

/// Returns consumed bytes, zero for incomplete input, -1 for invalid syntax,
/// -2 for the head limit and -3 for invalid arguments or insufficient space.
/// Mode 2 projects the nine-byte frame prefix to length, kind, flags, stream.
/// Modes 0/1 return minor, keep-alive, status, two line spans, field count and
/// four words per field. Status and the first span are mutually exclusive.
///
/// # Safety
/// Input must be readable for len bytes. Out must be aligned and writable for
/// capacity u32s. The buffers must not alias or be modified during this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn td_http_index_v1(
    input: *const u8,
    len: u32,
    mode: u32,
    out: *mut u32,
    capacity: u32,
) -> i32 {
    if input.is_null() || out.is_null() || !out.is_aligned() || capacity < 4 {
        return -3;
    }
    // SAFETY: Scoped, disjoint input and output from the caller, capped before slicing.
    let (bytes, index) = unsafe {
        (
            std::slice::from_raw_parts(input, (len as usize).min(MAX_BYTES)),
            std::slice::from_raw_parts_mut(out, (capacity as usize).min(8 + 4 * super::MAX_FIELDS)),
        )
    };
    let kind = match mode {
        0 => Kind::Request,
        1 => Kind::Response,
        2 => {
            let Some(h) = FrameHeader::parse(bytes) else {
                return 0;
            };
            index[..4].copy_from_slice(&[h.length, h.kind as u32, h.flags as u32, h.stream]);
            return 9;
        }
        _ => return -3,
    };
    let mut parser = BufferedParser::new(kind);
    let h = match parser.parse(bytes) {
        Ok(Some(head)) => head,
        Ok(None) => return 0,
        Err(Error::Limit) => return -2,
        Err(_) => return -1,
    };
    if index.len() < 8 + 4 * h.fields.len() {
        return -3;
    }
    let (status, a, b) = match h.start {
        Start::Request(m, t) => (0, m, t),
        Start::Response(s, r) => (s, 0..0, r),
    };
    index[..8].copy_from_slice(&[
        h.minor as u32,
        h.keep_alive as u32,
        status as u32,
        u32::from(a.start),
        u32::from(a.end),
        u32::from(b.start),
        u32::from(b.end),
        h.fields.len() as u32,
    ]);
    for (dst, (n, v)) in index[8..].as_chunks_mut::<4>().0.iter_mut().zip(h.fields) {
        dst.copy_from_slice(&[
            u32::from(n.start),
            u32::from(n.end),
            u32::from(v.start),
            u32::from(v.end),
        ]);
    }
    h.bytes.len() as i32
}
