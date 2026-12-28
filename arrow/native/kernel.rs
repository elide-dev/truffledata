#[allow(dead_code, non_camel_case_types)]
mod seam {
    #[cfg(not(cargo_seam))]
    include!("generated/seam_types.rs");
    #[cfg(all(cargo_seam, target_os = "linux", target_arch = "aarch64"))]
    include!("cargo/aapcs64.rs");
    #[cfg(all(cargo_seam, not(all(target_os = "linux", target_arch = "aarch64"))))]
    include!("cargo/seam_types.rs");
}
#[allow(unused_imports, unused_macros)]
mod checks {
    #[cfg(not(cargo_seam))]
    include!("generated/seam_impl.rs");
    #[cfg(all(cargo_seam, target_os = "linux", target_arch = "aarch64"))]
    include!("cargo/aapcs64_impl.rs");
    #[cfg(all(cargo_seam, not(all(target_os = "linux", target_arch = "aarch64"))))]
    include!("cargo/seam_impl.rs");
}

// The Java binding and the codec must agree on the directory layout.
const _: () = {
    assert!(seam::MAX_INPUT as usize == arrow_codec::MAX_INPUT);
    assert!(seam::MAX_COLUMNS as usize == arrow_codec::MAX_COLUMNS);
    assert!(seam::MAX_ROWS as usize == arrow_codec::MAX_ROWS);
    assert!(seam::DIRECTORY_STRIDE as usize == arrow_codec::DIRECTORY_STRIDE);
    assert!(seam::INT64 as u32 == arrow_codec::INT64);
    assert!(seam::FLOAT64 as u32 == arrow_codec::FLOAT64);
    assert!(seam::BOOL as u32 == arrow_codec::BOOL);
    assert!(seam::UTF8 as u32 == arrow_codec::UTF8);
    assert!(seam::BINARY as u32 == arrow_codec::BINARY);
};

#[unsafe(no_mangle)]
pub extern "C" fn td_arrow_fingerprint() -> *mut u8 {
    seam::ABI_FINGERPRINT.as_ptr().cast_mut()
}

fn status(result: Result<usize, arrow_codec::Error>) -> i32 {
    use arrow_codec::Error::*;
    match result {
        Ok(size) => i32::try_from(size).unwrap_or(-3),
        Err(Invalid) => -1,
        Err(Unsupported) => -2,
        Err(Limit) => -3,
        Err(DirectoryTooSmall) => -4,
    }
}

fn valid(ptr: *const u8, len: u64) -> bool {
    !ptr.is_null() && len <= u64::from(seam::MAX_INPUT)
}

/// # Safety
/// All regions must be live for the call. Input must remain immutable and directory
/// must be exclusively writable. The caller discards the directory on failure.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn td_arrow_decode(
    input: *const u8,
    length: u64,
    directory: *mut u8,
    capacity: u64,
) -> i32 {
    if !valid(input, length) || !valid(directory, capacity) {
        return -3;
    }
    // SAFETY: The ABI lends two disjoint regions for this call only.
    unsafe {
        status(arrow_codec::decode(
            std::slice::from_raw_parts(input, length as usize),
            std::slice::from_raw_parts_mut(directory, capacity as usize),
        ))
    }
}

/// Returns required size on success, including when capacity is insufficient.
/// Use retained_batch=1 only for the unchanged input and directory from a
/// successful decode. All independent column sources use 0.
///
/// # Safety
/// Input and directory must be readable and immutable. Output must be exclusively
/// writable and initialized. No region is retained beyond the call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn td_arrow_encode(
    input: *const u8,
    length: u64,
    directory: *const u8,
    directory_length: u64,
    output: *mut u8,
    capacity: u64,
    retained_batch: u32,
) -> i32 {
    if !valid(input, length) || !valid(directory, directory_length) || !valid(output, capacity) {
        return -3;
    }
    let write = match retained_batch {
        0 => arrow_codec::encode,
        1 => arrow_codec::encode_batch,
        _ => return -1,
    };
    // SAFETY: The ABI lends the inputs and a disjoint output for this call only.
    unsafe {
        status(write(
            std::slice::from_raw_parts(input, length as usize),
            std::slice::from_raw_parts(directory, directory_length as usize),
            std::slice::from_raw_parts_mut(output, capacity as usize),
        ))
    }
}

checks::assert_implementations!(seam);

#[cfg(test)]
mod abi_tests {
    use super::*;

    #[test]
    fn rejects_bad_extents_and_round_trips_empty_batch() {
        let mut out = [0u8; 1024];
        let empty = [0u8; 8];
        let mut dir = [0xff; 8];
        unsafe {
            assert_eq!(
                td_arrow_decode(std::ptr::null(), 0, dir.as_mut_ptr(), 8),
                -3
            );
            assert_eq!(
                td_arrow_decode(empty.as_ptr(), u64::MAX, dir.as_mut_ptr(), 8),
                -3
            );
            let len = td_arrow_encode(
                empty.as_ptr(),
                0,
                empty.as_ptr(),
                8,
                out.as_mut_ptr(),
                1024,
                0,
            );
            assert!((1..=1024).contains(&len));
            assert_eq!(
                td_arrow_decode(out.as_ptr(), len as u64, dir.as_mut_ptr(), 8),
                8
            );
            assert_eq!(dir, empty);
        }
    }
}
