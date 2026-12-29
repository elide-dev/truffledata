use super::*;
use truffledata_http::{Kind, Line, Parser};

pub fn run<const CLIENT: bool, const CHECK: bool>(b: &[u8], step: usize) -> Summary {
    let mut p = Parser::new(if CLIENT {
        Kind::Response
    } else {
        Kind::Request
    });
    let mut end = step.min(b.len());
    loop {
        if let Some(h) = p.parse(bb(&b[..end])).unwrap() {
            // Both transport baselines classify the method before handing off a head.
            if let Line::Request { method, .. } = h.line() {
                bb(incremental::Method::from_bytes(method));
            }
            bb(&h);
            if !CHECK {
                return Summary::default();
            }
            let range = |s: &[u8]| {
                let i = (s.as_ptr() as usize - b.as_ptr() as usize) as u32;
                i..i + s.len() as u32
            };
            let (code, first, second) = match h.line() {
                Line::Request { method, target } => (
                    incremental::Method::from_bytes(method) as u8,
                    range(method),
                    range(target),
                ),
                Line::Response { status, reason } => {
                    (status as u8, 0..u32::from(status), range(reason))
                }
            };
            return Summary(
                h.wire().len(),
                code,
                first,
                second,
                h.minor(),
                h.keep_alive(),
                h.fields().map(|(n, v)| (range(n), range(v))).collect(),
            );
        }
        assert!(end < b.len());
        end = (end + step).min(b.len());
    }
}
pub fn reference(b: &[u8], step: usize) -> Summary {
    let mut storage = [MaybeUninit::uninit(); 100];
    let mut end = step.min(b.len());
    let range = |s: &[u8]| {
        let i = (s.as_ptr() as usize - b.as_ptr() as usize) as u32;
        i..i + s.len() as u32
    };
    loop {
        let mut res = httparse::Response::new(&mut []);
        match httparse::ParserConfig::default()
            .parse_response_with_uninit_headers(&mut res, bb(&b[..end]), &mut storage)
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
                for h in res.headers.iter() {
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
                let code = res.code.unwrap();
                let ver = res.version.unwrap();
                return Summary(
                    len,
                    code as u8,
                    0..code as u32,
                    range(res.reason.unwrap().as_bytes()),
                    ver,
                    !close && (ver != 0 || keep),
                    headers,
                );
            }
        }
    }
}
