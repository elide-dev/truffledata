# TruffleData 0.22.0 release candidate

Upgrade the TruffleData BOM and change the GraalVM Maven repository to
`https://maven.elide.dev/gvm-elide/25.6.0-elide.6` together. Java 25 remains required.

- Dario Valdespino fixed the macOS reader load failure caused by system libc++ PMR imports. Release checks inspect the imports and verify that native artifacts declare a deployment target of macOS 11.0 or earlier.
- GraalVM CE and EE move to 25.6.0-elide.6 on Linux amd64, Linux arm64 and macOS arm64.
- Native builds use Myna 0.23.1, Elide toolchain 2026.12.1 and its recommended Rust beta dated 2026-11-28.
- TruffleCheck and its Error Prone plugin move together to 0.2.0.
- The BOM manages protobuf-java 4.36.2, PostgreSQL JDBC 42.7.15 and SQLite JDBC 3.54.1.0.
- H2 test coverage uses 2.5.252. Comparison builds use Jackson 2.23.0, FastCSV 4.4.1 and DSL-JSON 2.1.0.

The existing benchmark cards report earlier captures.
