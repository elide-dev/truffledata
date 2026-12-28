//! Model an embedder choosing the allocator and producing one static archive.
use std::ffi::CStr;
use truffledata_csv_native as csv;
use truffledata_json_native as json;
use truffledata_toml as toml;

#[global_allocator]
static HOST: std::alloc::System = std::alloc::System;

#[unsafe(no_mangle)]
pub extern "C" fn check_fingerprints() -> bool {
    // The C++ exports are NUL terminated. Arrow, Buffa and TOML return exactly 64 readable bytes.
    unsafe {
        let arrow = std::slice::from_raw_parts(truffledata_arrow::td_arrow_fingerprint(), 64);
        let buffa = std::slice::from_raw_parts(truffledata_buffa::td_buffa_fingerprint(), 64);
        let fingerprint = std::slice::from_raw_parts(toml::td_toml_fingerprint(), 64);
        let input = b"answer = 42";
        let mut ptr = 0;
        let len = toml::td_toml_parse(input.as_ptr(), input.len() as u64, &mut ptr);
        if len <= 0 || ptr == 0 {
            return false;
        }
        let packet = ptr as *mut u8;
        let table = *packet == toml::Tag::Table as u8;
        toml::td_toml_release(packet, len as u32);
        println!("{}", std::str::from_utf8(fingerprint).unwrap());
        println!("{}", std::str::from_utf8(buffa).unwrap());
        println!("{}", csv::SEAM_ABI);
        println!("{}", json::SEAM_ABI);
        table
            && arrow.iter().all(u8::is_ascii_hexdigit)
            && fingerprint.iter().all(u8::is_ascii_hexdigit)
            && buffa.iter().all(u8::is_ascii_hexdigit)
            && CStr::from_ptr(csv::td_csv_fingerprint().cast()).to_bytes() == csv::SEAM_ABI.as_bytes()
            && CStr::from_ptr(json::td_json_fingerprint().cast()).to_bytes() == json::SEAM_ABI.as_bytes()
    }
}
