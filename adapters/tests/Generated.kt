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
