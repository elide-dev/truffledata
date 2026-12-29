@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package bench

import com.fasterxml.jackson.databind.ObjectMapper
import dev.elide.truffledata.jackson.TruffleJsonFactory
import dev.elide.truffledata.json.JsonInput
import dev.elide.truffledata.json.JsonSession
import dev.elide.truffledata.kotlinx.TruffleJson
import dev.elide.truffledata.snakeyaml.TruffleYaml
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.EmptySerializersModule
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

@Serializable data class Condition(val type: String, val member: String? = null)

@Serializable data class Facet(val version: Int, val recipes: Map<String, List<Condition>>)

@Serializable data class Scripts(val scripts: Map<String, String> = emptyMap())

private fun lockfile(count: Int) = buildString {
    appendLine("lockfileVersion: '9.0'")
    appendLine("packages:")
    repeat(count) {
        appendLine("  demo-$it@1.0.0:")
        appendLine("    resolution: {integrity: sha512-example$it}")
    }
    appendLine("snapshots:")
    repeat(count) {
        appendLine("  demo-$it@1.0.0:")
        appendLine("    dependencies: {demo-${(it + 1) % count}: 1.0.0}")
    }
}

private fun recipes(count: Int) = buildString {
    repeat(count) {
        appendLine("---")
        appendLine("type: specs.openrewrite.org/v1beta/recipe")
        appendLine("name: org.example.Recipe$it")
        appendLine("preconditions:")
        appendLine("  - org.openrewrite.java.search.UsesType:")
        appendLine("      fullyQualifiedTypeName: org.example.Type$it")
        appendLine("      checkAssignability: false")
    }
}

private typealias Op = () -> Any

@Volatile private var result: Any? = null

private fun time(op: Op, millis: Long): Double {
    val start = System.nanoTime()
    var count = 0L
    var elapsed: Long
    do {
        repeat(8) { result = op() }
        count += 8
        elapsed = System.nanoTime() - start
    } while (elapsed < millis * 1_000_000)
    return elapsed.toDouble() / count
}

fun main(args: Array<String>) {
    val native = JsonInput.usesStaticBackend()
    val runtime = if (native) "svm" else "jvm"
    require(args[0] == runtime)
    val fork = args[1].toInt()
    val smoke = args.getOrNull(2) == "smoke"
    fun pair(name: String, input: String, stock: Op, adapter: Op) {
        val baseline = stock()
        check(baseline == adapter()) { "Output mismatch for $name" }
        if (smoke) return
        val bytes = input.encodeToByteArray().size
        repeat(4) {
            time(stock, 60)
            time(adapter, 60)
        }
        repeat(8) { round ->
            val first = (round + fork) % 2 == 0
            val a = time(if (first) stock else adapter, 80)
            val b = time(if (first) adapter else stock, 80)
            check(result == baseline)
            println(
                "$runtime,$fork,$name,$bytes,$round,$first,${if (first) a else b},${if (first) b else a}",
            )
        }
    }

    val codec = Facet.serializer()
    val facet =
        Facet(
            1,
            (0..15).associate {
                "org.example.Recipe$it" to
                    listOf(Condition("org.example.Type$it"), Condition("java.util.List", "add"))
            },
        )
    val json = Json.encodeToString(codec, facet)
    val bytes = json.encodeToByteArray()
    val format = TruffleJson.Default
    pair(
        "facet-read",
        json,
        { Json.decodeFromString(codec, json) },
        { format.decodeFromString(codec, json) },
    )
    pair(
        "facet-write",
        json,
        { Json.encodeToString(codec, facet) },
        { format.encodeToString(codec, facet) },
    )
    val fromBytes = {
        Json.decodeFromString(codec, bytes.decodeToString(throwOnInvalidSequence = true))
    }
    pair("facet-utf8", json, fromBytes, { format.decodeFromByteArray(codec, bytes) })
    if (native)
        JsonSession.open().use { session ->
            pair(
                "facet-session",
                json,
                fromBytes,
                { format.decodeFromByteArray(codec, bytes, session) },
            )
        }

    val manifest =
        """{"name":"example","scripts":{"test":"elide test","build":"elide build"},"dependencies":{""" +
            (0..63).joinToString(",") { """"demo-$it":"^1.2.$it"""" } +
            "}}"
    val node = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        allowComments = true
        allowTrailingComma = true
        isLenient = true
    }
    val probe = TruffleJson(EmptySerializersModule(), true, false)
    val scripts = Scripts.serializer()
    pair(
        "scripts-read",
        manifest,
        { node.decodeFromString(scripts, manifest) },
        { probe.decodeFromString(scripts, manifest) },
    )

    val mapper = ObjectMapper()
    val td = ObjectMapper(TruffleJsonFactory())
    pair("jackson-tree", manifest, { mapper.readTree(manifest) }, { td.readTree(manifest) })
    val utf8 = manifest.encodeToByteArray()
    pair("jackson-utf8", manifest, { mapper.readTree(utf8) }, { td.readTree(utf8) })

    val lock = lockfile(128)
    val stream = recipes(8)
    fun load(limit: Int) = Load(LoadSettings.builder().setCodePointLimit(limit).build())
    pair(
        "aube-load",
        lock,
        { load(64 shl 20).loadFromString(lock) },
        { TruffleYaml().use { it.load(lock)!! } },
    )
    pair(
        "recipe-stream",
        stream,
        { load(1 shl 20).loadAllFromString(stream).toList() },
        { TruffleYaml().use { it.loadAll(stream) } },
    )
    if (smoke) println("$runtime adapter comparisons passed")
}
