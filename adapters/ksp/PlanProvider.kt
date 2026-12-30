package dev.elide.truffledata.ksp

import com.google.devtools.ksp.processing.*
import com.google.devtools.ksp.symbol.*

private const val SERIALIZABLE = "kotlinx.serialization.Serializable"
private const val SERIAL_NAME = "kotlinx.serialization.SerialName"

class PlanProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor =
        Plans(environment.codeGenerator)
}

private class Plans(private val output: CodeGenerator) : SymbolProcessor {
    private val factories = mapOf(
        "kotlin.String" to "string",
        "kotlin.Boolean" to "bool",
        "kotlin.Byte" to "int8",
        "kotlin.Short" to "int16",
        "kotlin.Int" to "int32",
        "kotlin.Long" to "int64",
        "kotlin.Double" to "float64",
    )

    override fun process(resolver: Resolver): List<KSAnnotated> {
        resolver.getSymbolsWithAnnotation(SERIALIZABLE)
            .filterIsInstance<KSClassDeclaration>()
            .forEach(::generate)
        return emptyList()
    }

    // Keep the generic serializer path for anything outside the closed scalar contract.
    private fun generate(model: KSClassDeclaration) {
        val file = model.containingFile ?: return
        val ctor = model.primaryConstructor ?: return
        val name = model.simpleName.asString()
        val pkg = model.packageName.asString()
        val identifier = Regex("[A-Za-z_][A-Za-z_0-9]*")
        if (model.parentDeclaration != null || Modifier.DATA !in model.modifiers ||
            Modifier.PRIVATE in model.modifiers || model.typeParameters.isNotEmpty() ||
            ctor.parameters.size !in 1..64 || !name.matches(identifier) ||
            pkg.isNotEmpty() && !pkg.split('.').all { it.matches(identifier) } ||
            file.annotations.any { it.fullName().startsWith("kotlinx.serialization.") } ||
            model.annotations.any { annotation ->
                annotation.fullName() == "kotlinx.serialization.json.JsonIgnoreUnknownKeys" ||
                annotation.fullName() == SERIALIZABLE && annotation.arguments.any { arg ->
                    arg !in annotation.defaultArguments && arg.origin != Origin.SYNTHETIC
                }
            }) return

        val properties = model.getAllProperties().associateBy { it.simpleName.asString() }
        if (properties.size != ctor.parameters.size) return
        val fields = ctor.parameters.map { param ->
            val key = param.name?.asString() ?: return
            val property = properties[key] ?: return
            val type = param.type.resolve()
            val factory = factories[type.declaration.qualifiedName?.asString()] ?: return
            val annotations = (property.annotations + param.annotations + param.type.annotations).toList()
            if (annotations.any { it.fullName().startsWith("kotlinx.serialization.") &&
                it.fullName() != SERIAL_NAME }) return
            val wire = annotations.firstOrNull { it.fullName() == SERIAL_NAME }
                ?.arguments?.firstOrNull()?.value as? String ?: key
            "Field.$factory(${literal(wire)}, ${type.isMarkedNullable}, ${param.hasDefault})"
        }
        val holder = "${name}JsonPlan"
        val origin = Dependencies(false, file)
        val qualified = if (pkg.isEmpty()) holder else "$pkg.$holder"
        output.createNewFile(origin, pkg, holder).bufferedWriter().use { out ->
            val packageName = pkg.split('.').joinToString(".") { "`$it`" }
            if (pkg.isNotEmpty()) out.appendLine("package $packageName")
            val modelName = if (pkg.isEmpty()) "`$name`" else "$packageName.`$name`"
            out.appendLine("import $modelName as PlanModel")
            out.appendLine("""
                import dev.elide.truffledata.Field
                import dev.elide.truffledata.Schema
                import dev.elide.truffledata.json.JsonDecoder
                import dev.elide.truffledata.json.JsonPlan
                import dev.elide.truffledata.json.JsonStaticPlan
                import dev.elide.truffledata.kotlinx.RecordDecoder

                internal object $holder {
                    @JvmField val PLAN = JsonStaticPlan(Schema.of(
                        ${fields.joinToString(",\n                        ")}
                    ), emptyMap())

                    private fun checkedPlan(): JsonStaticPlan {
                        RecordDecoder.verify(PLAN.rootSchema(), PlanModel.serializer().descriptor)
                        return PLAN
                    }

                    fun bind(decoder: JsonDecoder) = Worker(checkedPlan().bind(decoder))
                    fun bind() = Worker(checkedPlan().bind())

                    class Worker internal constructor(private val plan: JsonPlan) : AutoCloseable {
                        fun decodeFromByteArray(bytes: ByteArray): PlanModel =
                            plan.decode(bytes).use { row ->
                                PlanModel.serializer().deserialize(RecordDecoder(row))
                            }

                        override fun close() = plan.close()
                    }
                }
            """.trimIndent())
        }
        // Only the immutable layout goes into the image heap. The worker, serializer
        // and native handles are created on the calling thread at runtime.
        val layout = listOf(
            "json.JsonStaticPlan", "json.JsonArenaTemplate", "tape.TypedLayout",
            "Schema", "DataArray", "Field", "Field\$Kind", "Constraints", "Constraints\$IntegerWidth",
        ).joinToString(",") { "dev.elide.truffledata.$it" }
        output.createNewFileByPath(origin,
            "META-INF/native-image/dev.elide.truffledata/$qualified/native-image", "properties")
            .bufferedWriter().use { it.appendLine("Args = --initialize-at-build-time=$qualified,$layout") }
    }

    private fun KSAnnotation.fullName() =
        annotationType.resolve().declaration.qualifiedName?.asString().orEmpty()

    // Encode every code unit so quotes, Kotlin templates and control characters stay data.
    private fun literal(value: String) = value.map {
        "\\u" + it.code.toString(16).padStart(4, '0')
    }.joinToString("", "\"", "\"")
}
