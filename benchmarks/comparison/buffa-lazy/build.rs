fn main() {
    println!("cargo:rustc-check-cfg=cfg(cargo_seam)");
    println!("cargo:rustc-cfg=cargo_seam");
    println!("cargo:rustc-check-cfg=cfg(buffa_probe)");
    println!("cargo:rustc-cfg=buffa_probe");
    buffa_build::Config::new()
        .files(&["probe.proto"])
        .includes(&["."])
        .generate_views(true)
        .lazy_views(true)
        .include_file("views.rs")
        .compile()
        .unwrap();
}
