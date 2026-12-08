# TruffleData 0.23.0

Use the TruffleData 0.23.0 BOM with the GraalVM repository at
`https://maven.elide.dev/gvm-elide/25.6.0-elide.10`. Java 25 is required.

- GraalVM CE and EE use 25.6.0-elide.10 on Linux amd64, Linux arm64 and macOS arm64.
- Native bindings use Myna 0.25.0. Native builds use Elide toolchain 2026.12.2 and its recommended Rust beta dated 2026-11-28.
- The Buffa adapter updates bytes to 1.12.2 and serde_json to 1.0.157. The Cargo builds for JSON and CSV use cc 1.13.0.
- Java build checks use NullAway 0.14.4 and Error Prone 2.53.0. The formatter uses google-java-format 2.0.0.

The benchmark cards report earlier measurements.
