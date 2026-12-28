#![no_main]

use libfuzzer_sys::fuzz_target;
use truffledata_arrow::{decode, encode, encode_batch};

#[path = "../check.rs"]
mod check;

fuzz_target!(|input: &[u8]| {
    check::ipc(input);
    check::columns(input);
    // Four control bytes and up to four three-byte edits. Leave larger
    // inputs to the wire and directory oracles.
    if input.len() <= 16 {
        check::labels(input);
    }
});
