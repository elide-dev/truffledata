"""Keep Kotlin inline bodies and the runtime version manifest for compiler plugins."""

load("@rules_java//java/common:java_info.bzl", "JavaInfo")

def _kotlin_import_impl(ctx):
    jar = ctx.file.jar
    return [
        JavaInfo(output_jar = jar, compile_jar = jar),
        DefaultInfo(files = depset([jar])),
    ]

kotlin_import = rule(
    implementation = _kotlin_import_impl,
    attrs = {"jar": attr.label(allow_single_file = [".jar"], mandatory = True)},
)
