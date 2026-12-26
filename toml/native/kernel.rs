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

// The standalone codec also builds under Cargo without generated files.
// Include the packet grammar and limits in the binding fingerprint and
// reject mismatches between the two descriptions at build time.
const _: () = {
    use toml_codec::Tag;
    assert!(seam::MAX_INPUT as usize == toml_codec::MAX_INPUT);
    assert!(seam::MAX_OUTPUT as usize == toml_codec::MAX_OUTPUT);
    assert!(seam::MAX_TOKENS as usize == toml_codec::MAX_TOKENS);
    assert!(seam::MAX_DEPTH as usize == toml_codec::MAX_DEPTH);
    assert!(seam::TAG_ERROR == Tag::Error as i32);
    assert!(seam::TAG_TABLE == Tag::Table as i32);
    assert!(seam::TAG_IMPLICIT == Tag::Implicit as i32);
    assert!(seam::TAG_DOTTED == Tag::Dotted as i32);
    assert!(seam::TAG_INLINE == Tag::Inline as i32);
    assert!(seam::TAG_ARRAY == Tag::Array as i32);
    assert!(seam::TAG_TABLES == Tag::Tables as i32);
    assert!(seam::TAG_END == Tag::End as i32);
    assert!(seam::TAG_KEY == Tag::Key as i32);
    assert!(seam::TAG_STRING == Tag::String as i32);
    assert!(seam::TAG_INTEGER == Tag::Integer as i32);
    assert!(seam::TAG_FLOAT == Tag::Float as i32);
    assert!(seam::TAG_FALSE == Tag::False as i32);
    assert!(seam::TAG_TRUE == Tag::True as i32);
    assert!(seam::TAG_DATE == Tag::Date as i32);
    assert!(seam::TAG_TIME == Tag::Time as i32);
    assert!(seam::TAG_DATE_TIME == Tag::DateTime as i32);
    assert!(seam::TAG_OFFSET_DATE_TIME == Tag::OffsetDateTime as i32);
};

#[unsafe(no_mangle)]
pub extern "C" fn td_toml_fingerprint() -> *mut u8 {
    seam::ABI_FINGERPRINT.as_ptr().cast_mut()
}

/// Both syntax errors and successful documents are owned packets. A positive
/// return transfers the packet and its exact byte length to the caller. A
/// failed call clears the pointer slot and transfers no ownership.
///
/// # Safety
/// The input must be readable and immutable throughout the call. The output
/// slot must be writable, aligned, and disjoint from the input.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn td_toml_parse(input: *const u8, length: u64, output: *mut u64) -> i32 {
    if output.is_null() {
        return -1;
    }
    unsafe { output.write(0) };
    if input.is_null() || length > u64::from(seam::MAX_INPUT) {
        return -1;
    }
    let bytes = unsafe { std::slice::from_raw_parts(input, length as usize) };
    let Ok(packet) = std::panic::catch_unwind(|| toml_codec::parse(bytes)) else {
        return -1;
    };
    let len = packet.len();
    if len == 0 || len > seam::MAX_OUTPUT as usize {
        return -1;
    }
    let ptr = Box::into_raw(packet.into_boxed_slice()).cast::<u8>();
    unsafe { output.write(ptr as u64) };
    len as i32
}

/// # Safety
/// Pass the exact pointer and length returned from a successful td_toml_parse
/// once, after the last read. No pointers into the packet remain valid.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn td_toml_release(result: *mut u8, length: u32) {
    let slice = std::ptr::slice_from_raw_parts_mut(result, length as usize);
    unsafe { drop(Box::from_raw(slice)) }
}

checks::assert_implementations!(seam);

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn failed_calls_do_not_reuse_an_old_output_pointer() {
        let mut out = u64::MAX;
        unsafe {
            assert_eq!(td_toml_parse(std::ptr::null(), 0, &mut out), -1);
            assert_eq!(out, 0);
            out = u64::MAX;
            let size = u64::from(seam::MAX_INPUT) + 1;
            assert_eq!(td_toml_parse(b"x".as_ptr(), size, &mut out), -1);
            assert_eq!(out, 0);
            assert_eq!(td_toml_parse(b"x".as_ptr(), 1, std::ptr::null_mut()), -1);
        }
    }

    #[test]
    fn packets_survive_the_input_and_can_be_freed_in_any_order() {
        fn read(input: &[u8]) -> (*mut u8, u32) {
            let mut ptr = 0;
            let n = unsafe { seam::ownership::parse(input, &mut ptr) };
            assert!(n > 0 && ptr != 0);
            (ptr as *mut u8, n as u32)
        }

        let mut input = b"name = 'first'".to_vec();
        let first = read(&input);
        let expected = toml_codec::parse(&input);
        input.fill(0);
        let error = read(&input);
        let empty = read(b"");
        unsafe {
            assert_eq!(*error.0, seam::TAG_ERROR as u8);
            td_toml_release(error.0, error.1);
            assert_eq!(
                std::slice::from_raw_parts(first.0, first.1 as usize),
                expected
            );
            td_toml_release(first.0, first.1);
            assert_eq!(*empty.0, seam::TAG_TABLE as u8);
            td_toml_release(empty.0, empty.1);
        }
    }
}
