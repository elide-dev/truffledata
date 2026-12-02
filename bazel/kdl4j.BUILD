load("@rules_java//java:defs.bzl", "java_library")

package(default_visibility = ["//visibility:public"])

genrule(
    name = "sources",
    srcs = glob(["kdl4j/src/main/java/dev/**/*.java"]),
    outs = ["kdl4j-internal.srcjar"],
    cmd = "$(location @truffledata//bazel:kdl4j_sources.py) $@ $(SRCS)",
    tools = ["@truffledata//bazel:kdl4j_sources.py"],
)

java_library(
    name = "kdl4j",
    srcs = [":sources"],
    deps = ["@maven//:org_jspecify_jspecify"],
)

genrule(
    name = "license",
    srcs = ["LICENSE.md"],
    outs = ["LICENSE-kdl4j"],
    cmd = "cp $< $@",
)
