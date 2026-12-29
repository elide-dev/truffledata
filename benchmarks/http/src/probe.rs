mod batch;
mod data;
mod incremental;
mod incremental_swap;
mod reparse;
mod reparse_swap;
use std::{hint::black_box as bb, mem::MaybeUninit, ops::Range};
type Span = Range<u32>;
#[derive(Debug, PartialEq, Default)]
struct Summary(usize, u8, Span, Span, u8, bool, Vec<(Span, Span)>);
fn standard<const CHECK: bool>(b: &[u8], step: usize) -> Summary {
    let mut storage = [MaybeUninit::uninit(); 100];
    let mut end = step.min(b.len());
    let range = |s: &[u8]| {
        let i = (s.as_ptr() as usize - b.as_ptr() as usize) as u32;
        i..i + s.len() as u32
    };
    loop {
        let mut req = httparse::Request::new(&mut []);
        match req
            .parse_with_uninit_headers(bb(&b[..end]), &mut storage)
            .unwrap()
        {
            httparse::Status::Partial => {
                assert!(end < b.len());
                end = (end + step).min(b.len())
            }
            httparse::Status::Complete(len) => {
                let mut close = false;
                let mut keep = false;
                let mut headers = Vec::new();
                for h in req.headers.iter() {
                    if h.name.eq_ignore_ascii_case("connection") {
                        close |= h
                            .value
                            .split(|&x| x == b',')
                            .any(|v| v.trim_ascii().eq_ignore_ascii_case(b"close"));
                        keep |= h
                            .value
                            .split(|&x| x == b',')
                            .any(|v| v.trim_ascii().eq_ignore_ascii_case(b"keep-alive"));
                    }
                    headers.push((range(h.name.as_bytes()), range(h.value)));
                }
                let m = req.method.unwrap().as_bytes();
                let ver = req.version.unwrap();
                let s = Summary(
                    len,
                    incremental::Method::from_bytes(m) as u8,
                    range(m),
                    range(req.path.unwrap().as_bytes()),
                    ver,
                    !close && (ver != 0 || keep),
                    headers,
                );
                bb(&s);
                if CHECK {
                    return s;
                }
                return Summary::default();
            }
        }
    }
}
fn h2lib(b: &[u8]) -> u64 {
    if b.len() < 9 {
        return 0;
    }
    let h = h2::frame::Head::parse(b);
    let id = u32::from(h.stream_id());
    if h.kind() != h2::frame::Kind::Data || h.flag() > 1 || id == 0 {
        return 0;
    }
    ((u32::from_be_bytes([0, b[0], b[1], b[2]]) as u64) << 32)
        | ((h.flag() as u64) << 31)
        | id as u64
}
fn fast(b: &[u8]) -> u64 {
    // SAFETY: read is limited to nine bytes and checks length first.
    unsafe { data::bemo_http2_data_header(b.as_ptr(), b.len() as u64) }
}

fn frame(b: &[u8]) -> u64 {
    let Some(h) = truffledata_http::FrameHeader::parse(b) else {
        return 0;
    };
    if !h.plain_data() {
        return 0;
    }
    (u64::from(h.length) << 32) | (u64::from(h.flags) << 31) | u64::from(h.stream)
}
