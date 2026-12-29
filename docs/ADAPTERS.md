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

The format implements `StringFormat` against kotlinx.serialization core 1.9.0. Use explicit generated serializer references in native applications to keep lookup static. Nested objects, signed primitives, finite floating point, characters, enums, lists, string-keyed maps, nullable fields, defaults and serial names are supported. The default rejects unknown keys and omits defaults. Pass a serializers module and the two booleans in order to configure them, for example `TruffleJson(module, true, false)` skips unknown values. Generated serializers handle required fields. Duplicate names reach the serializer in order.

Use the upstream format for code requiring the concrete `kotlinx.serialization.json.Json` type, JsonElement, JSON-specific serializers, polymorphic discriminators or inline and unsigned types. Error messages and numeric coercions differ. Kotlin writes use the Java JSON writer with a depth limit of 128. Strings are decoded directly in Java.

Each format can learn one compact output layout from a successful write. It keeps at most 512 serializer events and 256 field names, including string map keys of up to 64 UTF-16 units. Later writes compare every event and name, then emit fresh scalar values. Changed shapes, escaping, unsupported scalars and output beyond 2 KiB go through the checked writer without invoking the serializer twice. Use separate format instances when field names must remain isolated.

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

Native paths reuse TruffleData's generated Myna bindings, ABI verification and existing limits. The default native JSON limit is 64 MiB of input and depth 128. The Java text reader allows depth 1024. Existing opt-in cells flags retain their defaults. These are generic readers, with no automatic translation of serializer metadata into closed [static plans](STATIC_PLANS.md). See the [paired codec measurements](../benchmarks/results/adapters-20261229-optimized/README.md) for the individual workload results.

## Checks

Run `bazel test //adapters/tests:jvm //adapters/tests:native_test` for both runtime paths. The [native target](../adapters/tests/BUILD.bazel) shows static linkage and feature selection. The [runtime benchmark harness](../benchmarks/adapters/README.md) includes a smoke mode with stock library comparisons. The [generated Kotlin consumer](../adapters/tests/Generated.kt) can also be compiled with the Kotlin serialization compiler plugin and the adapter's runtime classpath and run as `GeneratedKt`.
