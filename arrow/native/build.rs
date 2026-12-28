// Cargo builds consume the checked-in Myna snapshot. Bazel generates the same
// files from arrow.seam and checks the snapshot in CI.
fn main() {
    println!("cargo:rustc-check-cfg=cfg(cargo_seam)");
    println!("cargo:rustc-cfg=cargo_seam");
}
