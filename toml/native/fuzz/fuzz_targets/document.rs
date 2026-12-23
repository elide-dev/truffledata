#![no_main]

use libfuzzer_sys::fuzz_target;
use truffledata_toml::parse;

#[path = "../check.rs"]
mod check;

fuzz_target!(|input: &[u8]| {
    check::document(input);
    check::escaped(input);
});
