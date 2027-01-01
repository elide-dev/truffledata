"""Generate a typed plan constant and initialize its holder when building a Native Image."""

load("@bazel_skylib//rules:write_file.bzl", "write_file")
load("@rules_java//java:defs.bzl", "java_library")
load("@rules_rust//rust:defs.bzl", "rust_binary")

def _rkyv_layout(name, java_package, class_name, element, root, field, rust_deps, testonly):
    # Only portable rkyv layouts belong in a cross-platform archive contract. The exec tool uses
    # the same schema crate and format-control features as the archive writer.
    source = name + "_layout.rs"
    layout = class_name + "Layout"
    write_file(
        name = name + "_layout_source",
        out = source,
        content = [
            "type Root = rkyv::Archived<" + root + ">;",
            # A field of an incompatible wire type must fail compilation even if its size matches.
            "const _: fn(&Root) -> &rkyv::Archived<Vec<" + element + ">> = |r| &r." + field + ";",
            "fn main() {",
            '    println!("package %s;");' % java_package,
            '    println!("final class %s {{");' % layout,
            '    println!("  static final int SIZE = {};", size_of::<Root>());',
            '    println!("  static final int ALIGN = {};", align_of::<Root>());',
            '    println!("  static final int OFFSET = {};", std::mem::offset_of!(Root, %s));' % field,
            '    println!("}}");',
            "}",
        ],
        testonly = testonly,
    )
    rust_binary(
        name = name + "_layout_tool",
        crate_name = "rkyv_layout",
        srcs = [source],
        crate_root = source,
        edition = "2024",
        deps = rust_deps + [Label("@crates//:rkyv")],
        testonly = testonly,
    )
    native.genrule(
        name = name + "_layout",
        tools = [":" + name + "_layout_tool"],
        outs = [name + "/" + layout + ".java"],
        cmd = "$(execpath :%s_layout_tool) > $@" % name,
        testonly = testonly,
    )

def _json_schema_impl(ctx):
    ctx.actions.run(
        executable = ctx.executable._generator,
        inputs = [ctx.file.schema],
        outputs = [ctx.outputs.out],
        arguments = [ctx.file.schema.path, ctx.attr.package, ctx.attr.class_name, ctx.outputs.out.path, "--plan-type", ctx.attr.plan_type],
        mnemonic = "CompileJsonSchema",
    )

_json_schema = rule(
    implementation = _json_schema_impl,
    attrs = {
        "schema": attr.label(allow_single_file = True, mandatory = True),
        "package": attr.string(mandatory = True),
        "plan_type": attr.string(mandatory = True),
        "class_name": attr.string(mandatory = True),
        "out": attr.output(mandatory = True),
        "_generator": attr.label(default = Label("//bazel:json_schema.py"), executable = True, cfg = "exec", allow_single_file = True),
    },
)

def static_plan_library(name, java_package, class_name, format, schema, deps = [], message_name = "", rust_root = "", rust_field = "", rust_deps = [], max_depth = 64, max_wire_bytes = 64 * 1024 * 1024, **kwargs):
    """Generate a typed build-time plan from the format-specific schema described in docs/STATIC_PLANS.md."""
    if (rust_root or rust_field or rust_deps) and (format != "rkyv" or not rust_root or not rust_field):
        fail("rkyv struct fields require rust_root and rust_field")
    sources = [":" + name + "_source"]
    testonly = kwargs.get("testonly", False)
    fqcn = java_package + "." + class_name
    image_types = []
    image_classes = [class_name + ".class"]
    if format == "rkyv":
        if schema not in ["BYTES", "U32", "I64"]:
            fail("Unsupported rkyv root: " + schema)
        typ = "dev.elide.truffledata.rkyv.RkyvPlan"
        value = typ + "." + schema
        if rust_root:
            element = {"BYTES": "u8", "U32": "u32", "I64": "i64"}[schema]
            _rkyv_layout(name, java_package, class_name, element, rust_root, rust_field, rust_deps, testonly)
            sources.append(":" + name + "_layout")
            layout = class_name + "Layout"
            value += ".field(%s.SIZE, %s.ALIGN, %s.OFFSET)" % (layout, layout, layout)
        image_classes.append(typ + ".class")
        libraries = [Label("//rkyv")]
    elif format in ["json", "yaml"]:
        typ = "dev.elide.truffledata.%s.%sStaticPlan" % (format, format.capitalize())
        layout = class_name + "Layout"
        _json_schema(
            name = name + "_layout",
            schema = schema,
            package = java_package,
            class_name = layout,
            plan_type = typ,
            out = name + "/" + layout + ".java",
            testonly = testonly,
        )
        sources.append(":" + name + "_layout")
        value = layout + ".create()"
        image_classes += [layout + ".class", typ + ".class"]
        libraries = [Label("//core"), Label("//" + format)]
    elif format in ["jvm", "v8"]:
        codec = "dev.elide.truffledata." + ("jvm.JvmSerialization" if format == "jvm" else "v8.V8")
        typ = codec + ".Plan"
        hints = "DESCRIPTORS" if format == "jvm" else "KEYS"
        value = "%s.compile(%s.%s, %s.BUDGET)" % (typ, schema, hints, schema)

        # Initialize only the supplied metadata and codec types. Class names in
        # Java serialization descriptors remain strings, even in a native image.
        image_classes += [
            schema + ".class",
            typ + ".class",
            codec + ".class",
            codec + ".Budget.class",
            "dev.elide.truffledata.Limits.class",
        ]
        if format == "jvm":
            image_classes += [codec + "." + t + ".class" for t in ["Descriptor", "Field", "Kind"]]
        image_types.append(codec + ("$Layout" if format == "jvm" else "$Key"))
        libraries = [Label("//core"), Label("//" + format)]
    elif format == "kdl":
        typ = "dev.elide.truffledata.kdl.KdlPlan"
        value = typ + ".compile(" + schema + ".SCHEMA, " + schema + ".NODE_PATH, " + schema + ".ARGUMENT_COUNT)"
        image_classes += [schema + ".class", typ + ".class"]
        libraries = [Label("//core"), Label("//kdl")]
    elif format == "csv":
        typ = "dev.elide.truffledata.csv.CsvPlan"
        value = typ + ".compile(" + schema + ".SCHEMA, " + schema + ".FORMAT)"
        image_classes += [schema + ".class", typ + ".class"]
        libraries = [Label("//csv"), Label("//core")]
    elif format == "bebop":
        if not message_name:
            fail("Expected the name of a Bebop root definition")
        pkg = "dev.elide.truffledata.bebop."
        typ = pkg + "BebopCodec"
        value = "%s.compile(%s.SCHEMA, new %sBebopType.Ref(%s), %s.PROFILE, %s.LIMITS)" % (
            typ,
            schema,
            pkg,
            json.encode(message_name),
            schema,
            schema,
        )
        image_classes += [schema + ".class", typ + ".class"]
        libraries = [Label("//bebop")]
    elif format == "capnp":
        typ = "dev.elide.truffledata.capnp.CapnpPlan<%s.Reader>" % schema
        value = "new dev.elide.truffledata.capnp.CapnpPlan<>(%s.factory)" % schema
        image_classes += [schema + ".class", schema + ".Factory.class"]
        image_types += [
            "dev.elide.truffledata.capnp.CapnpPlan",
            "org.capnproto.ReaderOptions",
            "org.capnproto.StructSize",
            "org.capnproto.StructList$Factory",
        ]
        libraries = [Label("//capnp")]
    elif format == "protobuf":
        if not message_name or max_depth < 1 or max_depth > 128 or max_wire_bytes < 0:
            fail("Expected a protobuf message name and valid decoding budgets")
        typ = "dev.elide.truffledata.protobuf.ProtoPlan"
        value = "%s.create(null, dev.elide.truffledata.Limits.DEFAULT, %d, %d).type(%s)" % (
            schema,
            max_depth,
            max_wire_bytes,
            json.encode(message_name),
        )

        # Only schema data lives in the image heap. Avoid initializing language contexts, native
        # backends, and application packages along with the descriptor-free generated contracts.
        image_types += ["dev.elide.truffledata." + t for t in [
            "Constraints",
            "Constraints$IntegerWidth",
            "Constraints$IntegerRange",
            "Constraints$Length",
            "Constraints$LengthUnit",
            "Constraints$Decimal",
            "DataArray",
            "ExactNumber",
            "Field",
            "Field$Kind",
            "Limits",
            "Missing",
            "Schema",
            "protobuf.ProtoJsonType",
            "protobuf.ProtoPlan",
            "protobuf.ProtoPlan$Model",
            "protobuf.ProtoPlan$Type",
            "protobuf.ProtoPlan$Kind",
            "protobuf.ProtoPlan$FieldPlan",
            "protobuf.ProtoPlan$EnumType",
        ]] + [schema]
        libraries = [Label("//core"), Label("//protobuf-runtime"), Label("@maven//:org_graalvm_truffle_truffle_api")]
    else:
        fail("Unsupported static plan format: " + format)

    write_file(
        name = name + "_source",
        out = name + "/" + class_name + ".java",
        content = [
            "package " + java_package + ";",
            "",
            "public final class " + class_name + " {",
            "  private " + class_name + "() {}",
            "  public static final " + typ + " PLAN = " + value + ";",
            "  public static final class BuildTime implements org.graalvm.nativeimage.hosted.Feature {",
            "    @Override public void afterRegistration(AfterRegistrationAccess access) {",
            "      org.graalvm.nativeimage.hosted.RuntimeClassInitialization.initializeAtBuildTime(" + ", ".join(image_classes) + ");",
        ] + ([
            "      org.graalvm.nativeimage.hosted.RuntimeClassInitialization.initializeAtBuildTime(" + ", ".join([json.encode(t) for t in image_types]) + ");",
        ] if image_types else []) + [
            "    }",
            "  }",
            "}",
        ],
        testonly = testonly,
    )
    write_file(
        name = name + "_metadata",
        out = name + "/META-INF/native-image/dev.elide.truffledata/" + fqcn + "/native-image.properties",
        content = ["Args = --features=" + fqcn + "$BuildTime"],
        testonly = testonly,
    )
    java_library(
        name = name,
        srcs = sources,
        resources = [":" + name + "_metadata"],
        resource_strip_prefix = "/".join([part for part in [native.package_name(), name] if part]),
        exports = libraries + deps,
        deps = libraries + deps + [Label("@maven//:org_graalvm_sdk_nativeimage")],
        **kwargs
    )
