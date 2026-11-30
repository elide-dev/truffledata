#![no_main]

use libfuzzer_sys::fuzz_target;
use rkyv::{Archive, Serialize, rancor::Failure};
use truffledata_rkyv::{Element, project};

#[derive(Archive, Serialize)]
struct Record {
    marker: i64,
    values: Vec<u32>,
}

fn payload(input: &[u8], span: i64, root: usize, width: usize) -> &[u8] {
    assert!(span >= 0);
    let start = (span >> 32) as usize;
    let length = span as u32 as usize;
    assert_eq!(length % width, 0);
    &input[..root][start..start.checked_add(length).unwrap()]
}

fuzz_target!(|input: &[u8]| {
    // Arbitrary bytes may be rejected. Every successful projection must be consumable entirely
    // within the prefix preceding the root, with an integral number of elements.
    for (kind, width) in [(Element::Bytes, 1), (Element::U32, 4), (Element::I64, 8)] {
        if let Some(span) = project(input, kind, 8, 4, 0) {
            let _ = payload(input, span, input.len().checked_sub(8).unwrap(), width);
        }
    }

    // Always reach a valid nested field too. Compare the projected wire bytes with the producer
    // values, independently of the validator's decision and returned offset.
    let mut words = input.chunks_exact(4);
    let record = Record {
        marker: 17,
        values: words
            .by_ref()
            .map(|word| u32::from_le_bytes(word.try_into().unwrap()))
            .collect(),
    };
    let expected = &input[..input.len() - words.remainder().len()];
    let archive = rkyv::to_bytes::<Failure>(&record).unwrap();
    let size = size_of::<ArchivedRecord>();
    let span = project(
        &archive,
        Element::U32,
        size as u32,
        align_of::<ArchivedRecord>() as u32,
        std::mem::offset_of!(ArchivedRecord, values) as u32,
    )
    .unwrap();
    assert_eq!(payload(&archive, span, archive.len() - size, 4), expected);
});
