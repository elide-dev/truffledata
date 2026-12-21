//! Model an embedder choosing the allocator and producing one static archive.
use std::ffi::CStr;
use truffledata_csv_native as csv;
use truffledata_json_native as json;

#[global_allocator]
static HOST: std::alloc::System = std::alloc::System;

#[unsafe(no_mangle)]
pub extern "C" fn check_fingerprints() -> bool {
    // The C++ exports are NUL terminated. Buffa returns exactly 64 readable bytes.
    unsafe {
        let buffa = std::slice::from_raw_parts(truffledata_buffa::td_buffa_fingerprint(), 64);
        println!("{}", std::str::from_utf8(buffa).unwrap());
        println!("{}", csv::SEAM_ABI);
        println!("{}", json::SEAM_ABI);
        buffa.iter().all(u8::is_ascii_hexdigit)
            && CStr::from_ptr(csv::td_csv_fingerprint().cast()).to_bytes() == csv::SEAM_ABI.as_bytes()
            && CStr::from_ptr(json::td_json_fingerprint().cast()).to_bytes() == json::SEAM_ABI.as_bytes()
    }
}
