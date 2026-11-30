#[allow(dead_code, non_camel_case_types)]
mod seam {
    include!("generated/seam_types.rs");
}
#[allow(unused_imports, unused_macros)]
mod checks {
    include!("generated/seam_impl.rs");
}

#[unsafe(no_mangle)]
pub extern "C" fn td_rkyv_fingerprint() -> *mut u8 {
    seam::ABI_FINGERPRINT.as_ptr().cast_mut()
}

/// # Safety
/// The caller provides an immutable, readable region for the duration of the call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn td_rkyv_project(
    input: *const u8,
    length: u64,
    kind: i32,
    size: u32,
    align: u32,
    field: u32,
) -> i64 {
    if input.is_null() || length > i32::MAX as u64 {
        return -1;
    }
    let bytes = unsafe { std::slice::from_raw_parts(input, length as usize) };
    use rkyv_projection::Element;
    let element = match kind {
        seam::BYTES => Element::Bytes,
        seam::U32 => Element::U32,
        seam::I64 => Element::I64,
        _ => return -1,
    };
    rkyv_projection::project(bytes, element, size, align, field).unwrap_or(-1)
}

/// Bounded leaf. All projected element types are primitives. The low-level rkyv validator
/// uses stack scratch and Failure, makes no callbacks, and takes no locks.
///
/// # Safety
/// As for td_rkyv_project. An over-budget call is rejected before touching the pointer.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn td_rkyv_project_small(
    input: *const u8,
    length: u64,
    kind: i32,
    size: u32,
    align: u32,
    field: u32,
) -> i64 {
    if length > u64::from(seam::MAX_LEAF_BYTES) {
        return -1;
    }
    unsafe { td_rkyv_project(input, length, kind, size, align, field) }
}

checks::assert_implementations!(seam);
