# Serialization adapters

These experimental libraries let an application select TruffleData at the format or factory construction site. The JSON adapters read tokens directly and leave object construction to the application's serializer. The YAML adapter returns ordinary Java collections and scalars. All three are optional and use the TruffleData BOM version.

| Maven artifact (group `dev.elide`) | Bazel target | Also needed |
| --- | --- | --- |
| `truffledata-kotlinx` | `//adapters:kotlinx` | Kotlin serialization compiler plugin for generated models |
| `truffledata-jackson` | `//adapters:jackson` | Your Jackson 2 databind dependency for ObjectMapper |
| `truffledata-snakeyaml` | `//adapters:snakeyaml` | One YAML backend as described below |

## Kotlin

```kotlin
import dev.elide.truffledata.kotlinx.TruffleJson
import kotlinx.serialization.Serializable

@Serializable
data class Item(val id: Int, val label: String? = null)

val json = TruffleJson.Default
val codec = Item.serializer()
val item = json.decodeFromByteArray(codec, bytes)
val text = json.encodeToString(codec, item)
val again = json.decodeFromString(codec, text)
```

The adapter implements `StringFormat` and `BinaryFormat` and depends on kotlinx.serialization core and JSON 1.9.0. Use explicit serializer references for static lookup in native applications. The default rejects unknown keys and omits defaults. The original constructor still works, for example `TruffleJson(module, true, false)` skips unknown values. For more options, pass a configured `kotlinx.serialization.json.Json`.

```kotlin
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
val manifests = TruffleJson(kotlinx.serialization.json.Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    prettyPrint = true
    allowComments = true
    allowTrailingComma = true
})

val tree = manifests.parseToJsonElement(text)
val model = manifests.decodeFromJsonElement(Item.serializer(), tree)
val updated = manifests.encodeToJsonElement(Item.serializer(), model)
manifests.encodeToStream(Item.serializer(), model, outputStream)
```

- TruffleData reads and writes JSON syntax. The adapter implements `JsonEncoder` and `JsonDecoder` for custom serializers and `JsonElement` fields. It uses kotlinx's in-memory tree conversion for typed tree calls and polymorphic subtrees. Sealed and registered polymorphic types support the default `type`, `classDiscriminator`, `@JsonClassDiscriminator` write-side `ClassDiscriminatorMode.NONE` and `useArrayPolymorphism`. Reading a polymorphic value still needs a way to identify its concrete type.
- Direct model reads deliver duplicate names in order. A tree keeps the last value per name. `@JsonNames` aliases apply on read, with primary names taking precedence. `decodeEnumsCaseInsensitive` also applies to enum aliases. Ambiguous matches fail. `@JsonIgnoreUnknownKeys` affects only the annotated class. Generated serializers enforce required fields and defaults. With `explicitNulls = false`, null object properties are omitted and missing required nullable fields become null. List and map values retain nulls. Use `Item.serializer().nullable` from `kotlinx.serialization.builtins` for nullable roots.
- Pretty output uses four spaces by default and accepts `prettyPrintIndent`. Compact and pretty output keep empty containers on one line. Output and parsed trees have a depth limit of 128.
- Strict text reads reject raw control characters, unpaired surrogates even in skipped fields and quoted numbers for numeric fields. Text syntax errors report a UTF-16 offset. Malformed UTF-8 reports a byte offset. Comments, trailing commas and unquoted strings (`isLenient`) are independent opt-ins. Relaxed inputs use the Java text reader. Explicit native sessions require strict syntax.
- `decodeFromStream` buffers one UTF-8 document up to 64 MiB before byte decoding. `encodeToByteArray` and `encodeToStream` buffer the encoded result. Neither stream method closes the caller's stream.
- Direct model support includes nested objects, value classes, signed and unsigned integers, finite floats, characters, enums, lists and string-keyed maps. Use upstream JSON for structured keys, naming strategies, special floats, coercion or discriminators on all objects.

Each format can learn one output layout from a successful write. It keeps at most 512 serializer events and 256 field names, including string map keys of up to 64 UTF-16 units. Later writes compare every event and name, then emit fresh scalar values. Changed shapes, escaping, unsupported scalars and output beyond 2 KiB go through the checked writer without invoking the serializer twice. Use separate format instances when field names must remain isolated.

### Generate a typed JSON reader with KSP

Build the experimental processor with `bazel build //adapters/ksp`. Add the resulting `bazel-bin/adapters/ksp/ksp.jar` to the KSP processor path alongside the usual Kotlin serialization compiler plugin. The [Bazel example](../adapters/tests/BUILD.bazel) runs KSP directly and compiles the generated Kotlin sources alongside the annotated models. Keep the processor off the application runtime classpath. The processor is a repository build target. It has no separate Maven publication.

For the `Item` above, KSP generates `ItemJsonPlan.PLAN` and an internal worker in the model package. Include generated resources so Native Image sees the initialization metadata. The immutable [static plan](STATIC_PLANS.md#json-schema) lives in the image heap. Bind once per worker thread and close on that thread. Each decode closes the typed row after the Kotlin serializer constructs the model.

```kotlin
// JVM with an open JsonJvm decoder. Use ItemJsonPlan.bind() for static Native Image.
ItemJsonPlan.bind(decoder).use { worker ->
    for (document in documents) {
        consume(worker.decodeFromByteArray(document))
    }
}
```

This is an explicit closed-schema byte reader. Each bind checks the generated field order, names, scalar types, nullability and optionality against the serializer before allocating a native handle. The reader rejects unknown and duplicate keys. It supports top-level non-generic serializable data classes with 1–64 constructor properties of type `String`, `Boolean`, `Byte`, `Short`, `Int`, `Long` or `Double`, including nullability, defaults and `@SerialName`. Models with aliases, custom serialization, collections or nested fields should use the ordinary adapter. The processor leaves existing serializer calls unchanged. See the [Bazel consumer](../adapters/tests/BUILD.bazel) and [worker tests](../adapters/tests/Plans.kt).

## Jackson 2

```java
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.elide.truffledata.jackson.TruffleJsonFactory;

record Item(int id, String label) {}

var mapper = new ObjectMapper(new TruffleJsonFactory());
Item item = mapper.readValue(bytes, Item.class);
String text = mapper.writeValueAsString(item);
```

The factory supplies a Jackson parser for strings and UTF-8 byte arrays including slices. It targets Jackson 2.23.1. Databind retains its modules, annotations and model construction. Jackson handles writes, character arrays and streaming inputs. Use strict JSON and one value per input. The native byte path validates the complete input up front. Java text tokenization is lazy, so enable `FAIL_ON_TRAILING_TOKENS` to check the remainder. Lenient grammar switches, accurate source locations, alternate byte encodings and multiple roots are outside this subset. Number conversion uses Jackson's numeric buffer and copies number spellings. Use the original factory for other input contracts.

Close manually opened parsers in try-with-resources, including on errors. ObjectMapper closes parsers it opens for whole inputs. `factory.createParser(message)` and Kotlin's `decodeFromMessage(codec, message)` borrow an existing JSON document. Keep the owner open on the same thread throughout.

With field-name canonicalization enabled, each factory can retain up to 256 short ASCII name hints. A factory using the default static backend also attempts to learn one layout from its first native document of at most 16 KiB. This supports compact objects with string or boolean leaves. The layout stores names, structure and punctuation. Subsequent reads check the full byte slice against it and materialize new values. Changed keys, escapes, non-ASCII text, whitespace differences or other mismatches use the normal Myna decoder. Explicit sessions always use their own decoder. Disable `JsonFactory.Feature.CANONICALIZE_FIELD_NAMES` before use to opt out of both optimizations.

## SnakeYAML-style plain data

```java
import dev.elide.truffledata.snakeyaml.TruffleYaml;

try (var yaml = new TruffleYaml()) {
  Object config = yaml.load("name: 'true'\nports: [80, 443]\n");
  String text = yaml.dump(config);
  var docs = yaml.loadAll("---\na\n---\nb\n");
}
```

Use `truffledata-yaml-snakeyaml` (`//yaml:snakeyaml`) for the JVM Java kernel, or supply a native FFM session with `new TruffleYaml(YamlJvm.openSession(library, TruffleYaml.OPTIONS))`. In a native image include `truffledata-yaml-native` (`//yaml:svm`) and link the YAML archive. The facade owns its session. Reuse it on one worker and close it at shutdown.

This is a separate API with YAML 1.2 core resolution. Both load methods accept strings or bytes. Results are detached ordered string-keyed maps, lists, strings, booleans, integers, finite doubles and null. Numeric input is limited to 1,000 characters. `loadAll` eagerly collects the documents. Duplicate keys, aliases, unknown tags and non-string keys are rejected. There is no reflective object construction, YAML 1.1 compatibility, graph identity, custom representer or comment preservation. Dump acyclic plain data only.

## Native Image

For the default JSON byte entry points, link the [JSON archive](JSON.md) and enable the first feature below. It installs a build-time marker. Native Image folds the selection and can discard the unused byte parser. Without the feature, these entry points use the portable UTF-8 decoder. The second feature is optional for applications using Jackson records.

```sh
--features=dev.elide.truffledata.json.JsonInputFeature,dev.elide.truffledata.jackson.JacksonRecordsFeature \
-Dtruffledata.jackson.records=com.example.Item,com.example.Order
```

Use binary class names, quoting dollar signs in nested types. The record feature registers canonical constructors and accessors, following directly nested records and arrays. List record types inside generic collections explicitly. Other Jackson models and modules may still require reachability metadata. Neither feature creates parsers, handles or sessions at build time.

**macOS**. When statically linking either parser on macOS with GraalVM 25, use the [compiler wrapper](../adapters/macos-cc.sh) with `-H:+UnlockExperimentalVMOptions -H:CCompilerPath="$PWD/adapters/macos-cc.sh" -H:-UnlockExperimentalVMOptions`. GraalVM's Apple linker command disables compact unwind tables. Without those tables malformed input can terminate the process when the C++ parser throws internally. The wrapper retains them. Linux needs no wrapper.

For repeated reads, open a [JSON session](JSON.md) per worker at runtime. Use `JsonSession.open()` in an image linked with the JSON archive or `JsonJvm.openSession(library, JsonLimits.DEFAULT)` with the JVM FFM artifact. Pass it to `json.decodeFromByteArray(codec, bytes, session)` or `new TruffleJsonFactory(session)`. Kotlin reads within a scoped borrow. Jackson transfers each tape to its parser so that early close and nested reads have independent ownership. The caller owns the JSON session. Keep session-backed mappers on that worker. The session overloads call the selected backend directly and do not require JsonInputFeature.

Native paths reuse TruffleData's generated Myna bindings, ABI verification and existing limits. The default native JSON limit is 64 MiB of input and depth 128. The Java text reader allows depth 1024. Existing opt-in cells flags retain their defaults. The Kotlin KSP reader is opt-in. See the [paired codec measurements](../benchmarks/results/adapters-20261229-optimized/README.md) for the individual workload results.

## Checks

Run `bazel test //adapters/tests:jvm //adapters/tests:generated //adapters/tests:typed //adapters/tests:native_test` for both runtime paths. The [native target](../adapters/tests/BUILD.bazel) shows static linkage and feature selection. The [runtime benchmark harness](../benchmarks/adapters/README.md) includes a smoke mode with stock library comparisons. Run `bazel test //tools/release:kotlinx_k2_test` for the [packaged Kotlin consumer](../tools/release/KotlinxConsumer.kt). It invokes JetBrains K2 2.5.0 and the matching serialization plugin directly, compiles the [compatibility suite](../adapters/tests/Generated.kt) and a KSP-generated reader against the publication JARs, and exercises both wire directions with the JVM native backend.
