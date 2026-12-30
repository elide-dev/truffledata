@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.serialization.builtins.*
import kotlinx.serialization.json.*
import dev.elide.truffledata.kotlinx.TruffleJson
import kotlinx.serialization.*
import kotlinx.serialization.modules.*

@Serializable
enum class Mode { ON, OFF }

@Serializable
data class Child(@SerialName("id") val number: Int, val label: String? = "default", val small: Byte = 0, val code: Short = 0)

@Serializable
data class Root(val values: Map<String, List<Child>>, val mode: Mode)

fun main() {
    val format = TruffleJson.Default
    val value = Root(mapOf("items" to listOf(Child(1), Child(2, null))), Mode.ON)
    val json = """{"values":{"items":[{"id":1},{"id":2,"label":null}]},"mode":"ON"}"""
    check(format.encodeToString(Root.serializer(), value) == json)
    // Repeat with fresh values, changed keys and optional members. Every branch must
    // remain byte-for-byte identical to the first-use writer.
    for (entry in listOf("items", "changed", "items")) {
        for (label in listOf("ok", "é", "💡", "line\nbreak", "x".repeat(4096), "default", null)) {
            val updated = Root(mapOf(entry to listOf(Child(-123), Child(Int.MIN_VALUE, label))), Mode.OFF)
            val encoded = format.encodeToString(Root.serializer(), updated)
            val cold = TruffleJson(EmptySerializersModule(), false, false)
            check(encoded == cold.encodeToString(Root.serializer(), updated))
            check(format.decodeFromString(Root.serializer(), encoded) == updated)
        }
    }
    check(format.decodeFromString(Root.serializer(), json) == value)
    check(format.decodeFromByteArray(Root.serializer(), json.encodeToByteArray()) == value)
    val relaxed = TruffleJson(EmptySerializersModule(), true, true)
    val extra = """{"extra":[{"nested":[1]}],"id":1}"""
    check(relaxed.decodeFromString(Child.serializer(), extra) == Child(1))
    check(relaxed.encodeToString(Child.serializer(), Child(1)) == """{"id":1,"label":"default","small":0,"code":0}""")
    for (bad in listOf(extra, "{}", """{"id":2147483648}""", """{"id":1}[]""")) {
        check(runCatching { format.decodeFromString(Child.serializer(), bad) }
            .exceptionOrNull() is SerializationException)
    }
    compatibility()
    extensions()
    println("Generated Kotlin checks passed")
}

@Serializable
data class Manifest(
    @JsonNames("name", "old") val title: String,
    val note: String?,
    val extra: JsonElement,
    val fallback: String? = "default",
)

interface Notification

@Serializable
sealed interface Event

@Serializable
@SerialName("created")
data class Created(val id: Int) : Event, Notification

@Serializable
@JsonClassDiscriminator("kind")
sealed interface Action

@Serializable
@SerialName("stop")
object Stop : Action

object Flexible : JsonTransformingSerializer<Child>(Child.serializer()) {
    override fun transformDeserialize(element: JsonElement) =
        if (element is JsonPrimitive) buildJsonObject { put("id", element.int) }
        else element
    override fun transformSerialize(element: JsonElement) = element.jsonObject.getValue("id")
}

private fun compatibility() {
    val strict = TruffleJson.Default
    val settings = Json {
        explicitNulls = false
        allowComments = true
        allowTrailingComma = true
        isLenient = true
        prettyPrint = true
    }
    val fmt = TruffleJson(settings)
    val codec = Manifest.serializer()
    val doc = """{/*key*/ old: sample, // trailing comma
        extra: [null, true, "é", 1.230e+02, {}, [],],}"""
    val value = fmt.decodeFromStream(codec, ByteArrayInputStream(doc.encodeToByteArray()))
    check(value == settings.decodeFromString(codec, doc))
    check(value.note == null && value.fallback == "default")
    val text = fmt.encodeToString(codec, value)
    check(text == settings.encodeToString(codec, value)) { text }
    val out = ByteArrayOutputStream()
    fmt.encodeToStream(codec, value, out)
    check(out.toByteArray().contentEquals(text.encodeToByteArray()))
    check(fmt.decodeFromJsonElement(codec, fmt.encodeToJsonElement(codec, value)) == value)
    check(fmt.parseToJsonElement(text) == fmt.encodeToJsonElement(codec, value))
    check(strict.encodeToString(JsonElement.serializer(), value.extra) ==
        """[null,true,"é",1.230e+02,{},[]]""")
    check(strict.decodeFromString(codec, """{"name":"t","note":null,"extra":null}""").extra == JsonNull)
    check(fmt.encodeToString(ListSerializer(String.serializer().nullable), listOf(null)) == "[\n    null\n]")
    val tabbed = Json {
        prettyPrint = true
        prettyPrintIndent = "\t"
    }
    val pretty = TruffleJson(tabbed)
    repeat(2) {
        check(pretty.encodeToString(Child.serializer(), Child(it)) ==
            tabbed.encodeToString(Child.serializer(), Child(it)))
    }
    val number = strict.parseToJsonElement("1.23e4").jsonPrimitive
    check(strict.encodeToString(JsonPrimitive.serializer(), number) == "1.23e4")
    check(runCatching { strict.encodeToString(JsonElement.serializer(), JsonUnquotedLiteral("1,2")) }.isFailure)
    val comments = TruffleJson(Json { allowComments = true })
    check(comments.parseToJsonElement("/* x */\"//text\"") == JsonPrimitive("//text"))
    check(runCatching { comments.parseToJsonElement("[1,]") }.isFailure)
    val commas = TruffleJson(Json { allowTrailingComma = true })
    check(commas.parseToJsonElement("[1,]") == JsonArray(listOf(JsonPrimitive(1))))
    for (bad in listOf("[,]", "{,}", "[1,,]", "/*x*/1", "foo"))
        check(runCatching { commas.parseToJsonElement(bad) }.isFailure)
    val maybe = Child.serializer().nullable
    check(strict.encodeToString(maybe, null) == "null")
    check(strict.decodeFromString(maybe, "null") == null)
    check(strict.decodeFromString(Flexible, "7") == Child(7))
    check(strict.encodeToString(Flexible, Child(7)) == "7")
    for (json in listOf(Json, Json { classDiscriminator = "@type" }, Json {
        classDiscriminatorMode = ClassDiscriminatorMode.NONE
    })) {
        val format = TruffleJson(json)
        val events = ListSerializer(Event.serializer())
        val items = listOf(Created(1))
        val encoded = format.encodeToString(events, items)
        check(encoded == json.encodeToString(events, items)) { encoded }
        if (json.configuration.classDiscriminatorMode != ClassDiscriminatorMode.NONE)
            check(format.decodeFromString(events, encoded) == items)
    }
    val registered = TruffleJson(Json {
        serializersModule = SerializersModule {
            polymorphic(Notification::class) { subclass(Created::class, Created.serializer()) }
        }
    })
    val open = PolymorphicSerializer(Notification::class)
    val message = registered.encodeToString(open, Created(42))
    check(message == """{"type":"created","id":42}""")
    check(registered.decodeFromString(open, message) == Created(42))
    check(strict.encodeToString(Action.serializer(), Stop) == """{"kind":"stop"}""")
    check(strict.decodeFromString(Action.serializer(), """{"kind":"stop"}""") == Stop)
    for (bad in listOf(doc, """{"a":1,}""", "[1,]", "{unquoted:true}", "/*no*/1")) {
        val error = runCatching { strict.parseToJsonElement(bad) }.exceptionOrNull()
        val bytesError = runCatching {
            strict.decodeFromByteArray(JsonElement.serializer(), bad.encodeToByteArray())
        }.exceptionOrNull()
        check(bytesError is SerializationException && "offset" in bytesError.message.orEmpty()) { "$bytesError" }
        check(error is SerializationException && "offset" in error.message.orEmpty()) { "$error" }
    }
}

@JvmInline
@Serializable
value class CustomerId(val raw: String)

@Serializable
@JsonIgnoreUnknownKeys
data class Envelope(val id: CustomerId, val child: Child)

@Serializable
@JsonIgnoreUnknownKeys
data class OpenModel(val code: Int)

@Serializable
data class Aliased(@JsonNames("id") val code: Int)

@Serializable
data class Widths(val b: UByte, val s: UShort, val i: UInt, val l: ULong)

@Serializable
enum class Status { @JsonNames("legacy") READY, DONE }

@Serializable
enum class Ambiguous { UPPER, upper }

private fun extensions() {
    val strict = TruffleJson.Default
    val key = CustomerId("a")
    val envelope = Envelope(key, Child(3))
    val text = """{"skip":[1],"id":"a","child":{"id":3}}"""
    check(strict.decodeFromString(Envelope.serializer(), text) == envelope)
    check(strict.encodeToString(Envelope.serializer(), envelope) == Json.encodeToString(Envelope.serializer(), envelope))
    check(runCatching {
        strict.decodeFromString(Envelope.serializer(), text.replace("\"id\":3", "\"id\":3,\"skip\":0"))
    }.exceptionOrNull() is SerializationException)
    val binary: BinaryFormat = strict
    val widths = Widths(UByte.MAX_VALUE, UShort.MAX_VALUE, UInt.MAX_VALUE, ULong.MAX_VALUE)
    val bytes = binary.encodeToByteArray(Widths.serializer(), widths)
    check(bytes.decodeToString() == Json.encodeToString(Widths.serializer(), widths))
    check(binary.decodeFromByteArray(Widths.serializer(), bytes) == widths)
    for (bad in listOf("-1", "256", "1.0")) {
        check(runCatching { strict.decodeFromString(UByte.serializer(), bad) }
            .exceptionOrNull() is SerializationException)
    }
    check(runCatching { strict.decodeFromString(ULong.serializer(), "18446744073709551616") }
        .exceptionOrNull() is SerializationException)
    val relaxed = TruffleJson(Json { decodeEnumsCaseInsensitive = true })
    check(relaxed.decodeFromString(Status.serializer(), "\"LeGaCy\"") == Status.READY)
    check(relaxed.decodeFromString(Status.serializer(), "\"done\"") == Status.DONE)
    check(runCatching { relaxed.decodeFromString(Ambiguous.serializer(), "\"Upper\"") }
        .exceptionOrNull() is SerializationException)
    val array = TruffleJson(Json { useArrayPolymorphism = true })
    val encoded = array.encodeToString(Event.serializer(), Created(9))
    check(encoded == """["created",{"id":9}]""")
    check(array.decodeFromString(Event.serializer(), encoded) == Created(9))
}
