import dev.elide.truffledata.kotlinx.TruffleJson
import kotlinx.serialization.*
import kotlinx.serialization.modules.EmptySerializersModule

@Serializable
enum class Mode { ON, OFF }

@Serializable
data class Child(@SerialName("id") val number: Int, val label: String? = "default")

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
    check(relaxed.encodeToString(Child.serializer(), Child(1)) == """{"id":1,"label":"default"}""")
    for (bad in listOf(extra, "{}", """{"id":2147483648}""", """{"id":1}[]""")) {
        check(runCatching { format.decodeFromString(Child.serializer(), bad) }
            .exceptionOrNull() is SerializationException)
    }
    println("Generated Kotlin checks passed")
}
