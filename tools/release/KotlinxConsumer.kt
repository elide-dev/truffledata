import dev.elide.truffledata.json.JsonJvm
import dev.elide.truffledata.kotlinx.TruffleJson
import java.nio.file.Path
import kotlinx.serialization.json.Json

/** Exercise the packaged libraries from an ordinary JetBrains K2 compilation. */
object KotlinxConsumer {
    @JvmStatic
    fun main(args: Array<String>) {
        main() // Generated.kt runs the adapter compatibility suite.
        JsonJvm.open(Path.of(args.single())).use { decoder ->
            ChildJsonPlan.bind(decoder).use { worker ->
                for (model in listOf(Child(1), Child(2, null), Child(-3, "π", -1, 300))) {
                    val serializer = Child.serializer()
                    val stock = Json.encodeToString(serializer, model)
                    val bytes = TruffleJson.Default.encodeToByteArray(serializer, model)
                    check(Json.decodeFromString(serializer, bytes.decodeToString()) == model)
                    check(worker.decodeFromByteArray(stock.encodeToByteArray()) == model)
                }
            }
        }
        println("JetBrains K2 packaged consumer passed")
    }
}
