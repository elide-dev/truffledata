#![allow(dead_code)]
include!("probe.rs");
#[unsafe(no_mangle)]
pub unsafe extern "C" fn bench(i: i32, ptr: *const u8, length: i32, step: i32) -> u64 {
    // SAFETY: only called with a live direct segment from the fixed, checked corpus.
    let b = unsafe { std::slice::from_raw_parts(ptr, length as usize) };
    if i == 6 {
        return fast(b);
    }
    if i == 7 {
        return h2lib(b);
    }
    if i == 10 {
        return frame(b);
    }
    if i == 11 {
        batch::buffered::<false, false>(b, step as usize);
        return 0;
    }
    if i >= 8 {
        let parser = match i {
            8 => batch::reference,
            9 => batch::run::<true, false>,
            12 => batch::buffered::<true, false>,
            _ => unreachable!(),
        };
        bb(parser(b, step as usize));
        return 0;
    }
    let parser = [
        incremental::run::<false>,
        reparse::run::<false>,
        standard::<false>,
        incremental_swap::run::<false>,
        reparse_swap::run::<false>,
        batch::run::<false, false>,
    ][i as usize];
    parser(b, step as usize);
    0
}
