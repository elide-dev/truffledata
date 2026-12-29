#[allow(dead_code)]
mod seam {
    include!("generated/seam_types.rs");
}
include!("generated/seam_impl.rs");
assert_implementations!();

#[unsafe(no_mangle)]
pub extern "C" fn td_grpc_v1_fingerprint() -> *mut u8 {
    seam::ABI_FINGERPRINT.as_ptr().cast_mut()
}

/// # Safety
/// The first five input bytes must be readable when length is at least five.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn td_grpc_v1_inspect(input: *const u8, length: u64, maximum: u32) -> i64 {
    if input.is_null() || length < 5 {
        return -1;
    }
    // SAFETY: the caller lends a readable prefix, aligned to one byte.
    match grpc_codec::inspect(unsafe { &*input.cast::<[u8; 5]>() }, maximum) {
        Ok(n) => i64::from(n),
        Err(grpc_codec::Error::Compression) => -2,
        Err(grpc_codec::Error::Limit) => -3,
        Err(_) => -4,
    }
}

/// # Safety
/// The first five output bytes must be exclusively writable when capacity is at least five.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn td_grpc_v1_prefix(output: *mut u8, capacity: u64, size: u32) -> i32 {
    if output.is_null() || capacity < 5 {
        return -1;
    }
    let mut header = [0; grpc_codec::HEADER];
    if grpc_codec::prefix(&mut header, size).is_err() {
        return -1;
    }
    // SAFETY: the exclusive output may be uninitialized and cannot alias our stack.
    unsafe { std::ptr::copy_nonoverlapping(header.as_ptr(), output, header.len()) };
    0
}
