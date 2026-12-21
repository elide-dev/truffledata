// Included only in the isolated Cargo probe, using the decoder's own test helpers.
use super::*;
use buffa::{LazyMessageView, MessageView};
use std::{hint::black_box, time::Instant};
include!(concat!(env!("OUT_DIR"), "/views.rs"));
use probe::RowLazyView;

fn sample<T>(name: &str, mut run: impl FnMut() -> T) {
    let (_, allocations) = allocation_probe::allocations(&mut run);
    let start = Instant::now();
    for _ in 0..20000 {
        black_box(run());
    }
    println!(
        "{name} {:.1} ns {allocations} allocations",
        start.elapsed().as_nanos() as f64 / 20000.0
    );
}

#[test]
fn compare_lazy() {
    let c = projected_schema();
    let mask = projection_program(&c, &[&[0], &[]], Projection::LAZY, 0);
    // Child contains malformed UTF-8. Even an omitted lazy child must be valid.
    let invalid = [8, 7, 26, 3, 10, 1, 0xff];
    assert!(probe::RowView::decode_view(&invalid).is_err());
    let view = RowLazyView::decode_lazy(&invalid).unwrap();
    assert_eq!(view.id, 7);
    assert!(view.child.get().is_err());
    assert!(view.to_owned_message().is_err());
    assert_eq!(
        projected_slab(&c, &invalid, &mask, FLAG_BORROWING),
        Err(MALFORMED)
    );

    let mut bytes = vec![8, 7, 26, 5, 10, 1, b'x', 16, 3];
    for i in 1..=16 {
        bytes.extend([34, 5, 10, 1, b'y', 16, i]);
    }
    let wire = bytes.as_slice();
    let lazy = RowLazyView::decode_lazy(wire).unwrap();
    let projected = projected_slab(&c, wire, &mask, FLAG_BORROWING).unwrap();
    assert_eq!(projected_slot(&c, &projected, 0) as i64, lazy.id);
    let full = |row: &RowLazyView| {
        row.id
            + row.child.get().unwrap().unwrap().count
            + row.items.iter().map(|v| v.unwrap().count).sum::<i64>()
    };
    assert_eq!(full(&lazy), 146);
    println!(
        "wire={} view_inline={} projected={} owning={}",
        wire.len(),
        std::mem::size_of_val(&lazy),
        projected.len(),
        slab(&c, wire).unwrap().len()
    );

    let mut out = vec![0; projected.len()];
    let mut result = seam::SlabResult {
        bytes: 0,
        records: 0,
        handles: 0,
        flags: seam::SlabFlags::NONE,
        error: 0,
        cells: 0,
        string_bytes: 0,
    };
    let mut decode = || {
        // As in projection_ffi_normal_and_critical_match_without_allocations.
        let status = unsafe {
            ffi_decode_slab_small(
                (&c as *const Compiled).cast(),
                black_box(wire).as_ptr(),
                wire.len() as u64,
                FLAG_BORROWING,
                mask.as_ptr(),
                out.as_mut_ptr(),
                out.len() as u64,
                DEPTH,
                MAX_SLAB,
                &mut result,
            )
        };
        assert_eq!(status, 0);
        projected_slot(&c, &out, 0)
    };
    assert_eq!(decode(), 7);
    for _ in 0..5 {
        sample("slab-sparse", &mut decode);
        sample("eager-sparse", || {
            probe::RowView::decode_view(black_box(wire)).unwrap().id
        });
        sample("view-sparse", || {
            RowLazyView::decode_lazy(black_box(wire)).unwrap().id
        });
        sample("view-parse", || {
            RowLazyView::decode_lazy(black_box(wire)).unwrap()
        });
        sample("view-first", || {
            RowLazyView::decode_lazy(black_box(wire))
                .unwrap()
                .child
                .get()
                .unwrap()
                .unwrap()
                .count
        });
        sample("view-warm", || {
            black_box(&lazy).child.get().unwrap().unwrap().count
        });
        sample("view-full", || {
            full(&RowLazyView::decode_lazy(black_box(wire)).unwrap())
        });
        sample("view-detach", || {
            black_box(&lazy).to_owned_message().unwrap()
        });
    }
}
