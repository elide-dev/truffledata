//! Embed the codec and its C ABI in the host's Rust runtime.
#[path = "lib.rs"]
mod toml_codec;
pub use toml_codec::*;

include!("kernel.rs");
