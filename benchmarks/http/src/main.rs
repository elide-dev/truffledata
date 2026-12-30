#![allow(dead_code)]
include!("probe.rs");
use std::time::Instant;
fn measure(name: &str, names: &[&str], unit: usize, mut run: impl FnMut(usize, usize)) {
    let mut counts = vec![];
    for i in 0..names.len() {
        let mut count = 1;
        loop {
            let t = Instant::now();
            run(i, count);
            if t.elapsed().as_millis() >= 4 {
                counts.push(count);
                break;
            }
            count *= 2;
        }
    }
    for r in 0..24 {
        for j in 0..names.len() {
            let i = if r % 2 == 0 {
                (j + r / 2) % names.len()
            } else {
                (names.len() - 1 - j + r / 2) % names.len()
            };
            let n = counts[i];
            let t = Instant::now();
            run(i, n);
            println!(
                "{name},{r},{},{:.5}",
                names[i],
                t.elapsed().as_secs_f64() * 1e9 / (unit * n) as f64
            );
        }
    }
}
fn main() {
    let mut args = std::env::args().skip(1);
    let prepare = match (args.next().as_deref(), args.next()) {
        (None, None) => false,
        (Some("--prepare"), None) => true,
        _ => panic!("usage: head-probe [--prepare]"),
    };
    let get = "GET /resource?q=1 HTTP/1.1\r\nHost: localhost\r\nAccept: */*\r\n\r\n";
    let post = "POST /rpc?q=123 HTTP/1.1\r\nHost: localhost\r\nContent-Length: 250\r\nContent-Type: application/json\r\nAccept: application/json\r\nAuthorization: Bearer test\r\nUser-Agent: sample/2\r\nConnection: keep-alive\r\nX-Trace: 544\r\n\r\n";
    let many = format!(
        "GET / HTTP/1.1\r\nHost: localhost\r\n{}\r\n",
        (0..64)
            .map(|i| format!("X-Key-{i}: 1234567890abcdef\r\n"))
            .collect::<String>()
    );
    let long = format!(
        "GET / HTTP/1.1\r\nHost: localhost\r\nCookie: sid={}\r\n\r\n",
        "a".repeat(4096)
    );
    for (name, s) in [
        ("get", get),
        ("post", post),
        ("headers", many.as_str()),
        ("cookie", long.as_str()),
    ] {
        let b = s.as_bytes();
        for step in [b.len(), 32, 8] {
            std::fs::create_dir_all("inputs").unwrap();
            std::fs::write(format!("inputs/{}-{}", name, step), b).unwrap();
            let a = incremental::run::<true>(b, step);
            assert_eq!(a, reparse::run::<true>(b, step));
            assert_eq!(a, incremental_swap::run::<true>(b, step));
            assert_eq!(a, reparse_swap::run::<true>(b, step));
            assert_eq!(a, batch::run::<false, true>(b, step));
            assert_eq!(a, batch::buffered::<false, true>(b, step));
            assert_eq!(a, standard::<true>(b, step));
            if prepare {
                continue;
            }
            measure(
                &format!("{}-{}", name, step),
                &[
                    "incremental",
                    "reparse",
                    "httparse",
                    "inc25",
                    "re24",
                    "batch",
                ],
                1,
                |i, n| {
                    let parser = [
                        incremental::run::<false>,
                        reparse::run::<false>,
                        standard::<false>,
                        incremental_swap::run::<false>,
                        reparse_swap::run::<false>,
                        batch::run::<false, false>,
                    ][i];
                    for _ in 0..n {
                        parser(bb(b), bb(step));
                    }
                },
            );
        }
    }
    let response = "HTTP/1.1 200 OK\r\nContent-Length: 123\r\nContent-Type: text/plain\r\nConnection: keep-alive\r\nServer: sample\r\n\r\n";
    let large = many
        .replace("GET / HTTP/1.1", "HTTP/1.1 302 Found")
        .replace("Host: localhost", "Location: /next");
    for (name, s) in [("response", response), ("large", large.as_str())] {
        let b = s.as_bytes();
        for step in [b.len(), 32, 8] {
            std::fs::write(format!("inputs/{}-{}", name, step), b).unwrap();
            let reference = batch::reference(b, step);
            assert_eq!(reference, batch::run::<true, true>(b, step));
            assert_eq!(reference, batch::buffered::<true, true>(b, step));
            if prepare {
                continue;
            }
            measure(
                &format!("{}-{}", name, step),
                &["httparse", "batch"],
                1,
                |i, n| {
                    let parser = [batch::reference, batch::run::<true, false>][i];
                    for _ in 0..n {
                        bb(parser(bb(b), bb(step)));
                    }
                },
            );
        }
    }
    for mix in [false, true] {
        let frames: Vec<_> = (0..1024u32)
            .map(|i| {
                let id = (i * 2 + 1).to_be_bytes();
                [
                    0,
                    (i >> 3) as u8,
                    i as u8,
                    if mix && i % 5 == 0 { 1 } else { 0 },
                    (i % 2) as u8,
                    id[0],
                    id[1],
                    id[2],
                    id[3],
                ]
            })
            .collect();
        for b in &frames {
            assert_eq!(fast(b), h2lib(b));
            assert_eq!(fast(b), frame(b));
        }
        if prepare {
            continue;
        }
        measure(
            if mix { "mixed" } else { "data" },
            &["peek", "h2", "frame"],
            frames.len(),
            |i, n| {
                let f = [fast, h2lib, frame][i];
                for _ in 0..n {
                    for b in &frames {
                        bb(f(bb(b)));
                    }
                }
            },
        );
    }
}
