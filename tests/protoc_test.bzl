"""Check the compiler actually consumed by contract and fixture generation."""

load("@bazel_skylib//lib:unittest.bzl", "analysistest", "asserts")

def _prebuilt_protoc_impl(ctx):
    env = analysistest.begin(ctx)
    compilers = [
        f
        for action in analysistest.target_actions(env)
        for f in action.inputs.to_list()
        if f.basename in ("protoc", "protoc.exe")
    ]
    asserts.equals(env, 1, len(compilers), "expected one protoc input")
    for compiler in compilers:
        asserts.true(env, compiler.is_source, "protoc was built from source: " + compiler.path)
    return analysistest.end(env)

prebuilt_protoc_test = analysistest.make(_prebuilt_protoc_impl)
