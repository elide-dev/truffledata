//! Bounded Arrow IPC streams over caller-owned buffers.
#[rustfmt::skip]
#[allow(non_camel_case_types, mismatched_lifetime_syntaxes)]
mod r#gen;
mod codec;
pub use codec::*;

#[cfg(cargo_seam)]
extern crate self as arrow_codec;
#[cfg(cargo_seam)]
include!("../kernel.rs");

#[cfg(test)]
#[path = "../fuzz/check.rs"]
mod fuzz;
