//! Copy to benchmarks/http/src/bin/held.rs. From benchmarks/http, run
//! cargo run --release --locked --bin held > held.tsv
//!
//! Single-threaded allocation diagnostic, separate from timing and peak RSS.
//! Each reader owns its index and borrows one independent wire per retained
//! response. Inputs are prepared before measurement. The outer Vec is counted
//! separately so index allocation and in-place representation remain visible.
//! Counts reflect requested Rust layouts, excluding allocator metadata, rounding,
//! stack scratch, wire data, and any memory cached after free. Each buffered
//! parse must leave all counters unchanged until detach_index. Every batch
//! must release its table and indexes before a row can be reported.

use std::{
    alloc::{GlobalAlloc, Layout, System},
    hint::black_box,
    mem::{MaybeUninit, size_of},
    ops::Range,
    sync::atomic::{AtomicUsize, Ordering::Relaxed},
};
use truffledata_http::{
    BufferedParser, FieldIndex, Head, Kind, Line, MAX_BYTES, MAX_FIELDS, PackedHead, Parser,
};

#[global_allocator]
static SYSTEM: Counting = Counting;
struct Counting;
static ALLOCS: AtomicUsize = AtomicUsize::new(0);
static REALLOCS: AtomicUsize = AtomicUsize::new(0);
static FREES: AtomicUsize = AtomicUsize::new(0);
static REQUESTED: AtomicUsize = AtomicUsize::new(0);
static RELEASED: AtomicUsize = AtomicUsize::new(0);

// SAFETY: All layouts, pointers, and sizes pass unchanged to System. No
// allocations, I/O, or locks occur in the counters.
unsafe impl GlobalAlloc for Counting {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        let p = unsafe { System.alloc(layout) };
        if !p.is_null() {
            ALLOCS.fetch_add(1, Relaxed);
            REQUESTED.fetch_add(layout.size(), Relaxed);
        }
        p
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        unsafe { System.dealloc(ptr, layout) };
        FREES.fetch_add(1, Relaxed);
        RELEASED.fetch_add(layout.size(), Relaxed);
    }

    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, size: usize) -> *mut u8 {
        let p = unsafe { System.realloc(ptr, layout, size) };
        if !p.is_null() {
            REALLOCS.fetch_add(1, Relaxed);
            RELEASED.fetch_add(layout.size(), Relaxed);
            REQUESTED.fetch_add(size, Relaxed);
        }
        p
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
struct Counts {
    allocs: usize,
    reallocs: usize,
    frees: usize,
    requested: usize,
    released: usize,
}

fn counts() -> Counts {
    Counts {
        allocs: ALLOCS.load(Relaxed),
        reallocs: REALLOCS.load(Relaxed),
        frees: FREES.load(Relaxed),
        requested: REQUESTED.load(Relaxed),
        released: RELEASED.load(Relaxed),
    }
}

impl Counts {
    fn live_since(self, start: Self) -> usize {
        (self.requested - start.requested) - (self.released - start.released)
    }
}

type Span = Range<u16>;

fn span(wire: &[u8], value: &[u8]) -> Span {
    let start = (value.as_ptr() as usize)
        .checked_sub(wire.as_ptr() as usize)
        .unwrap();
    let end = start + value.len();
    assert!(end <= wire.len() && wire.len() <= MAX_BYTES);
    start.try_into().unwrap()..end.try_into().unwrap()
}

#[derive(Debug, PartialEq)]
struct Response<'a> {
    wire: &'a [u8],
    status: u16,
    reason: Span,
    minor: u8,
    keep_alive: bool,
    fields: Vec<(Span, Span)>,
}

fn reference(wire: &[u8], step: usize) -> Response<'_> {
    let mut slots = [MaybeUninit::uninit(); MAX_FIELDS];
    for end in (step..).step_by(step) {
        let mut response = httparse::Response::new(&mut []);
        let prefix = &wire[..end.min(wire.len())];
        let status = httparse::ParserConfig::default()
            .parse_response_with_uninit_headers(&mut response, black_box(prefix), &mut slots)
            .unwrap();
        let httparse::Status::Complete(n) = status else {
            assert!(prefix.len() < wire.len());
            continue;
        };
        assert_eq!(n, wire.len());
        let minor = response.version.unwrap();
        let (mut close, mut keep) = (false, false);
        let mut fields = Vec::with_capacity(response.headers.len());
        for field in response.headers.iter() {
            if field.name.eq_ignore_ascii_case("connection") {
                for token in field.value.split(|&b| b == b',') {
                    let token = token.trim_ascii();
                    close |= token.eq_ignore_ascii_case(b"close");
                    keep |= minor == 0 && token.eq_ignore_ascii_case(b"keep-alive");
                }
            }
            fields.push((span(wire, field.name.as_bytes()), span(wire, field.value)));
        }
        return Response {
            wire: &wire[..n],
            status: response.code.unwrap(),
            reason: span(wire, response.reason.unwrap().as_bytes()),
            minor,
            keep_alive: !close && (minor != 0 || keep),
            fields,
        };
    }
    unreachable!()
}

fn owning(wire: &[u8], step: usize) -> Head<'_> {
    let mut parser = Parser::new(Kind::Response);
    for end in (step..wire.len()).step_by(step) {
        assert!(parser.parse(black_box(&wire[..end])).unwrap().is_none());
    }
    parser.parse(black_box(wire)).unwrap().unwrap()
}

fn detached(wire: &[u8], step: usize) -> Head<'_> {
    let start = counts();
    let mut parser = BufferedParser::new(Kind::Response);
    for end in (step..wire.len()).step_by(step) {
        assert!(parser.parse(black_box(&wire[..end])).unwrap().is_none());
    }
    let head = parser.parse(black_box(wire)).unwrap().unwrap();
    assert_eq!(counts(), start, "allocation before detach_index");
    head.detach_index()
}

fn packed(wire: &[u8], step: usize) -> PackedHead<'_> {
    let start = counts();
    let mut parser = BufferedParser::new(Kind::Response);
    for end in (step..wire.len()).step_by(step) {
        assert!(parser.parse(black_box(&wire[..end])).unwrap().is_none());
    }
    let head = parser.parse(black_box(wire)).unwrap().unwrap();
    assert_eq!(counts(), start, "allocation before pack_index");
    head.pack_index()
}

// Check every retained view after the originating parser and its scratch have
// gone away. Verify exact offsets even where the fixture repeats field values.
fn verify<F: FieldIndex>(head: &Head<'_, F>, wire: &[u8], expected: &Response<'_>) {
    assert_eq!(head.wire().as_ptr(), wire.as_ptr());
    assert_eq!(head.wire(), expected.wire);
    let Line::Response { status, reason } = head.line() else {
        panic!("unexpected request");
    };
    assert_eq!(status, expected.status);
    assert_eq!(span(wire, reason), expected.reason);
    assert_eq!(head.minor(), expected.minor);
    assert_eq!(head.keep_alive(), expected.keep_alive);
    assert_eq!(head.fields().len(), expected.fields.len());
    for ((name, value), (n, v)) in head.fields().zip(&expected.fields) {
        assert_eq!(span(wire, name), *n);
        assert_eq!(span(wire, value), *v);
    }
}

fn measure<'a, T>(
    reader: &str,
    wires: &'a [Vec<u8>],
    step: usize,
    expected: &Response<'_>,
    parse: impl Fn(&'a [u8], usize) -> T,
    verify: impl Fn(&T, &[u8], &Response<'_>),
) {
    let n = wires.len();
    let started = std::time::Instant::now();
    let start = counts();
    let mut heads = Vec::<T>::with_capacity(n);
    let ready = counts();
    let table = ready.live_since(start);
    assert_eq!(table, size_of::<T>() * n);
    assert_eq!(ready.allocs - start.allocs, 1);
    for wire in wires {
        heads.push(parse(black_box(wire), step));
    }
    let held = counts();
    let parsed_ns = started.elapsed().as_nanos();
    for (head, wire) in black_box(&heads).iter().zip(wires) {
        verify(head, wire, expected);
    }
    let verified_ns = started.elapsed().as_nanos();
    assert_eq!(counts(), held, "verification allocated");
    // The optional Linux snapshot happens after the allocation counters
    // have been recorded, with the wires and every verified head still live.
    let snapshot = if std::env::var_os("TD_HELD_SMAPS").is_some() {
        let rollup = std::fs::read_to_string("/proc/self/smaps_rollup").unwrap();
        let kib = |key: &str| {
            rollup
                .lines()
                .find_map(|l| l.strip_prefix(key))
                .unwrap()
                .split_whitespace()
                .next()
                .unwrap()
                .parse::<u64>()
                .unwrap()
        };
        Some((kib("Rss:"), kib("Anonymous:")))
    } else {
        None
    };
    drop(black_box(heads));
    let done = counts();
    assert_eq!(done.live_since(start), 0, "unreleased index storage");
    assert_eq!(done.allocs - start.allocs, done.frees - start.frees);
    if std::env::var_os("TD_HELD_TIMING").is_some() {
        eprintln!("elapsed {parsed_ns} {verified_ns}");
    }
    if let Some((rss, anon)) = snapshot {
        eprintln!("snapshot {rss} {anon}");
    }
    println!(
        "{reader}\t{}\t{}\t{step}\t{n}\t{}\t{}\t{}\t{}\t{}\t{table}\t{}\t{}\t{}\t{}",
        expected.fields.len(),
        expected.wire.len(),
        held.allocs - ready.allocs,
        held.reallocs - ready.reallocs,
        held.frees - ready.frees,
        held.requested - ready.requested,
        held.live_since(ready),
        held.live_since(start),
        (held.allocs - ready.allocs) as f64 / n as f64,
        held.live_since(ready) as f64 / n as f64,
        held.live_since(start) as f64 / n as f64,
    );
}

fn main() {
    let large = std::fs::read("inputs/large-1821").unwrap();
    assert_eq!(large.len(), 1821);
    let full = reference(&large, large.len());
    assert_eq!(full.fields.len(), 65);
    assert_eq!(full.status, 302);
    println!(
        "reader\tfields\twire_bytes\tstep\theads\tindex_allocs\tindex_reallocs\tindex_frees_before_drop\tindex_bytes_requested\tindex_bytes_live\ttable_bytes_live\ttotal_bytes_live\tindex_allocs_per_head\tindex_bytes_per_head\ttotal_bytes_per_head"
    );
    for fields in [65, 5, 16] {
        // Preserve original field spelling and ordering, closing shorter prefixes
        // with the same empty line as the full response.
        let mut wire = large[..full.fields[fields - 1].1.end as usize].to_vec();
        wire.extend_from_slice(b"\r\n\r\n");
        if fields == 65 {
            assert_eq!(wire, large);
        }
        let expected = reference(&wire, wire.len());
        assert_eq!(expected.fields.len(), fields);
        for step in [8, 32, wire.len()] {
            for n in [1, 256, 4096] {
                let wires = vec![wire.clone(); n];
                measure("td-owning", &wires, step, &expected, owning, verify);
                measure("td-packed", &wires, step, &expected, packed, verify);
                measure("td-detached", &wires, step, &expected, detached, verify);
                measure(
                    "httparse-u16",
                    &wires,
                    step,
                    &expected,
                    reference,
                    |h, w, target| {
                        assert_eq!(h.wire.as_ptr(), w.as_ptr());
                        assert_eq!(h, target);
                    },
                );
            }
        }
    }
}
