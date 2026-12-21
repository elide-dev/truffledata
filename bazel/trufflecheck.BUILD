load("@rules_java//java:defs.bzl", "java_library")

java_library(
    name = "policy",
    srcs = glob(["policy/src/main/java/**/*.java"]),
    resource_strip_prefix = "policy/src/main/resources",
    resources = glob(["policy/src/main/resources/**"]),
)

java_library(
    name = "rules",
    srcs = glob(["errorprone/src/main/java/**/*.java"]),
    # Upstream inspects javac trees as strings and selects suggestion severity for fixed arrays.
    # RestrictedApi enforces its own error severity. Exempt only this third-party library.
    javacopts = [
        "-Xep:TreeToString:WARN",
        "-Xep:RestrictedApi:OFF",
    ] + ["--add-exports=jdk.compiler/com.sun.tools.javac.%s=ALL-UNNAMED" % part for part in [
        "api",
        "code",
        "tree",
        "util",
    ]],
    resource_strip_prefix = "errorprone/src/main/resources",
    resources = glob(["errorprone/src/main/resources/**"]),
    visibility = ["//visibility:public"],
    deps = [
        ":policy",
        "@maven//:com_google_errorprone_error_prone_annotation",
        "@maven//:com_google_errorprone_error_prone_check_api",
        "@maven//:javax_inject_javax_inject",
    ],
)
