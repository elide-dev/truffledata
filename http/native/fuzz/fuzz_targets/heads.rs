#![no_main]
use libfuzzer_sys::fuzz_target;
use truffledata_http::{BufferedParser, FrameHeader, Kind, Parser};
fuzz_target!(|b: &[u8]| {
    let mut index = [0u32; 408];
    for mode in 0..3 {
        // SAFETY: Live input and separate, aligned output for the declared sizes.
        let result = unsafe {
            truffledata_http::ffi::td_http_index_v1(
                b.as_ptr(),
                b.len() as u32,
                mode,
                index.as_mut_ptr(),
                408,
            )
        };
        if result > 0 && mode != 2 {
            assert!((result as usize) <= b.len() && index[7] <= 100);
            for pair in index[8..8 + 4 * index[7] as usize].chunks_exact(2) {
                assert!(pair[0] <= pair[1] && pair[1] <= result as u32);
            }
        }
    }
    if let Some(h) = FrameHeader::parse(b) {
        assert_eq!(h.length, u32::from_be_bytes([0, b[0], b[1], b[2]]));
        assert_eq!(
            h.stream,
            u32::from_be_bytes(b[5..9].try_into().unwrap()) & 0x7fff_ffff
        );
        assert_eq!(h.plain_data(), b[3] == 0 && b[4] <= 1 && h.stream != 0);
    }
    for kind in [Kind::Request, Kind::Response] {
        let reference = Parser::new(kind).parse(b);
        if let Ok(Some(h)) = &reference {
            std::hint::black_box(h.line());
            for field in h.fields() {
                std::hint::black_box(field);
            }
        }
        let mut p = Parser::new(kind);
        let mut buffered = BufferedParser::new(kind);
        let step = 1 + b.last().copied().unwrap_or(0) as usize % 31;
        let mut end = step.min(b.len());
        loop {
            let actual = p.parse(&b[..end]);
            let borrowed = buffered.parse(&b[..end]);
            if let Ok(Some(h)) = &actual {
                let packed = Parser::new(kind)
                    .parse(&b[..end])
                    .unwrap()
                    .unwrap()
                    .pack_index();
                assert_eq!(packed.line(), h.line());
                for ((n, v), (raw_n, raw_v)) in packed.fields().zip(h.fields()) {
                    assert_eq!(n.as_ptr_range(), raw_n.as_ptr_range());
                    assert_eq!(v.as_ptr_range(), raw_v.as_ptr_range());
                }
                assert!(packed.fields().eq(h.fields()));
            }
            assert_eq!(borrowed.map(|h| h.map(|head| head.detach_index())), actual);
            if end == b.len() || !matches!(actual, Ok(None)) {
                match (actual, reference) {
                    (Err(_), Err(_)) => {}
                    (x, y) => assert_eq!(x, y),
                }
                break;
            }
            end = (end + step).min(b.len());
        }
    }
});
