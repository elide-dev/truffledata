//! Allocation-free checked projections of rkyv 0.8 aligned, little-endian, 32-bit archives.
use rkyv::{Archived, api::low::access_pos, rancor::Failure};

/// The high half is the byte offset and the low half the byte length. Java slices its own
/// original storage, so native code never lends a pointer beyond the duration of the call.
fn span<T>(input: &[u8], elements: &[T]) -> Option<i64> {
    let len = size_of_val(elements);
    if len == 0 {
        return Some(0);
    }
    let start = elements
        .as_ptr()
        .addr()
        .checked_sub(input.as_ptr().addr())?;
    input.get(start..start.checked_add(len)?)?;
    Some(((start as i64) << 32) | len as i64)
}

pub enum Element {
    Bytes,
    U32,
    I64,
}

/// Validate the selected archived vector. Other fields of the containing root are never read.
pub fn project(input: &[u8], kind: Element, size: u32, align: u32, field: u32) -> Option<i64> {
    if input.len() > i32::MAX as usize {
        return None;
    }
    let root = input.len().checked_sub(size as usize)?;
    let field = field as usize;
    if !align.is_power_of_two()
        || (input.as_ptr().addr() + root) % align as usize != 0
        || field.checked_add(size_of::<Archived<Vec<u8>>>())? > size as usize
    {
        return None;
    }
    let pos = root + field;
    // Payload belongs to the subtree preceding the enclosing root. Restrict the returned
    // slice to that prefix as well as bytechecking the archived field at its actual address.
    let payload = &input[..root];
    match kind {
        Element::Bytes => span(
            payload,
            access_pos::<Archived<Vec<u8>>, Failure>(input, pos).ok()?,
        ),
        Element::U32 => span(
            payload,
            access_pos::<Archived<Vec<u32>>, Failure>(input, pos).ok()?,
        ),
        Element::I64 => span(
            payload,
            access_pos::<Archived<Vec<i64>>, Failure>(input, pos).ok()?,
        ),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn projects_serialized_vectors() {
        let bytes = rkyv::to_bytes::<Failure>(&vec![0x10203040u32, u32::MAX]).unwrap();
        assert_eq!(project(&bytes, Element::U32, 8, 4, 0), Some(8));
        assert_eq!(&bytes[..4], &[0x40, 0x30, 0x20, 0x10]);
        let longs = rkyv::to_bytes::<Failure>(&vec![i64::MIN, -12]).unwrap();
        assert_eq!(project(&longs, Element::I64, 8, 4, 0), Some(16));
        let empty = rkyv::to_bytes::<Failure>(&Vec::<u8>::new()).unwrap();
        assert_eq!(project(&empty, Element::Bytes, 8, 4, 0), Some(0));
        assert_eq!(project(&bytes[..3], Element::U32, 8, 4, 0), None);
        assert_eq!(project(&bytes, Element::U32, 8, 4, 3), None);
    }
    #[test]
    fn payload_cannot_alias_the_enclosing_root() {
        #[derive(rkyv::Archive, rkyv::Serialize)]
        struct Record {
            id: i64,
            values: Vec<u32>,
        }
        let mut bytes = rkyv::to_bytes::<Failure>(&Record {
            id: 7,
            values: vec![1, 2],
        })
        .unwrap();
        let size = size_of::<ArchivedRecord>() as u32;
        let align = align_of::<ArchivedRecord>() as u32;
        let field = std::mem::offset_of!(ArchivedRecord, values) as u32;
        assert_eq!(project(&bytes, Element::U32, size, align, field), Some(8));
        let header = bytes.len() - size as usize + field as usize;
        bytes[header..header + 4].copy_from_slice(&(-(field as i32)).to_le_bytes());
        assert_eq!(project(&bytes, Element::U32, size, align, field), None);
    }
}
