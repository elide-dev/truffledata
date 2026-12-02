# TruffleData 0.20.0

Maven and Gradle applications can now use all seven format readers. Import `dev.elide:truffledata-bom:0.20.0` and add the artifacts you need.

- **Cap’n Proto** — `dev.elide:truffledata-capnp` reads unpacked frames using your generated Java schema and includes the matching runtime as a transitive dependency.
- **rkyv** — `dev.elide:truffledata-rkyv` brings in the generated bindings. Resolve the shared library for JVM use or the static archive for Native Image. Prebuilt classifiers cover Linux x86-64, Linux AArch64 and macOS AArch64.

Both readers remain experimental. Applications can construct plans directly in Java. The Bazel rules remain available for schema-specific build-time plan generation. [Consumption examples](https://github.com/elide-dev/truffledata/blob/v0.20.0/docs/STATIC_PLANS.md#reader-jars)
