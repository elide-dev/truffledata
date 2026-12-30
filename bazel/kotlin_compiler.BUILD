load("@rules_java//java:defs.bzl", "java_binary", "java_import")

# JetBrains CLI distribution. Keep its own stdlib and support jars on the tool
# side only. Consumers compile and run with the versions declared in the POM.
java_import(
    name = "compiler",
    jars = [
        "lib/annotations-13.0.jar",
        "lib/kotlin-compiler.jar",
        "lib/kotlin-reflect.jar",
        "lib/kotlin-stdlib.jar",
        "lib/kotlinx-coroutines-core-jvm.jar",
    ],
)

java_binary(
    name = "kotlinc",
    main_class = "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
    visibility = ["//visibility:public"],
    runtime_deps = [":compiler"],
)

exports_files(["lib/kotlin-serialization-compiler-plugin.jar"])
