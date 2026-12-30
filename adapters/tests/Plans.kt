import dev.elide.truffledata.json.JsonJvm
import dev.elide.truffledata.kotlinx.RecordDecoder
import kotlinx.serialization.SerializationException
import java.nio.file.Path

fun main(args: Array<String>) {
    JsonJvm.open(Path.of(args.single())).use { decoder ->
        exercise(ChildJsonPlan.bind(decoder))
    }
}

object NativeModels {
    @JvmStatic fun main(args: Array<String>) {
        dev.elide.truffledata.adapters.AdapterChecks.main(args)
        main()
        exercise(ChildJsonPlan.bind())
    }
}

private fun exercise(worker: ChildJsonPlan.Worker) {
    worker.use {
        check(runCatching {
            RecordDecoder.verify(ChildJsonPlan.PLAN.rootSchema(), Created.serializer().descriptor)
        }.exceptionOrNull() is SerializationException)
        val compact = """{"code":32767,"id":5,"small":-128}"""
        check(worker.decodeFromByteArray(compact.encodeToByteArray()) ==
            Child(5, small = Byte.MIN_VALUE, code = Short.MAX_VALUE))
        repeat(3) {
            check(worker.decodeFromByteArray("""{"id":1}""".encodeToByteArray()) == Child(1))
            check(worker.decodeFromByteArray("""{"label":null,"id":-2}""".encodeToByteArray()) == Child(-2, null))
            check(worker.decodeFromByteArray("""{"id":3,"label":"🍎"}""".encodeToByteArray()) == Child(3, "🍎"))
        }
        for (bad in listOf("{}", """{"id":1,"small":128}""", """{"id":2147483648}""", """{"id":1,"id":2}""", """{"id":1,"extra":2}""")) {
            check(runCatching { worker.decodeFromByteArray(bad.encodeToByteArray()) }.isFailure) { bad }
        }
    }
    check(runCatching { worker.decodeFromByteArray("{}".encodeToByteArray()) }
        .exceptionOrNull() is IllegalStateException)
    println("Kotlin generated plan checks passed")
}
