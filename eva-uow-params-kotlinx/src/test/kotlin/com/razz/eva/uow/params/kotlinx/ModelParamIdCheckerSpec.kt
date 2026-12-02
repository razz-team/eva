@file:OptIn(ExperimentalCompilerApi::class)

package com.razz.eva.uow.params.kotlinx

import com.razz.eva.uow.params.kotlinx.compiler.UowParamsCompilerPluginRegistrar
import com.tschuchort.compiletesting.JvmCompilationResult
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlinx.serialization.compiler.extensions.SerializationComponentRegistrar
import java.io.OutputStream

class ModelParamIdCheckerSpec : ShouldSpec({

    val declarations = """
        package probe

        import com.razz.eva.domain.Model
        import com.razz.eva.domain.ModelId
        import com.razz.eva.domain.ModelState
        import com.razz.eva.uow.ModelParam
        import com.razz.eva.uow.params.kotlinx.UowParams
        import kotlinx.serialization.Contextual
        import kotlinx.serialization.KSerializer
        import kotlinx.serialization.MetaSerializable
        import kotlinx.serialization.Polymorphic
        import kotlinx.serialization.Serializable
        import kotlinx.serialization.Transient
        import kotlinx.serialization.descriptors.PrimitiveKind.STRING
        import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
        import kotlinx.serialization.encoding.Decoder
        import kotlinx.serialization.encoding.Encoder

        @Serializable
        @JvmInline
        value class TextId(override val id: String) : ModelId<String>

        enum class Shade : ModelId<Shade> {
            LIGHT,
            DARK { override fun toString() = "dark" },
            ;

            override val id: Shade get() = this
        }

        @MetaSerializable
        annotation class Wire

        @Wire
        @JvmInline
        value class WiredId(override val id: String) : ModelId<String>

        data class PlainId(override val id: String) : ModelId<String>

        typealias PlainKey = PlainId

        @Serializable
        open class OpenId(override val id: String) : ModelId<String>

        @Serializable
        sealed interface SealedId : ModelId<String>

        @Serializable
        data class GenericId<T>(override val id: String) : ModelId<String>

        abstract class Probe<ID : ModelId<out Comparable<*>>>(id: ID, state: ModelState<ID, Nothing>) :
            Model<ID, Nothing>(id, state)

        typealias Param<ID> = ModelParam<ID, Probe<ID>>

        object Masked : KSerializer<Any> {
            override val descriptor = PrimitiveSerialDescriptor("Masked", STRING)
            override fun serialize(encoder: Encoder, value: Any) = encoder.encodeString("***")
            override fun deserialize(decoder: Decoder): Any = error("not decoded")
        }

        object MaskedText : KSerializer<TextId> {
            override val descriptor = PrimitiveSerialDescriptor("MaskedText", STRING)
            override fun serialize(encoder: Encoder, value: TextId) = encoder.encodeString("***")
            override fun deserialize(decoder: Decoder): TextId = error("not decoded")
        }

        abstract class Masking<T> : KSerializer<T> {
            override val descriptor = PrimitiveSerialDescriptor("Masking", STRING)
            override fun serialize(encoder: Encoder, value: T) = encoder.encodeString("***")
            override fun deserialize(decoder: Decoder): T = error("not decoded")
        }

        object MaskedTextViaBase : Masking<TextId>()

        interface TextSerializer : KSerializer<TextId>

        object MaskedTextViaInterface : TextSerializer {
            override val descriptor = PrimitiveSerialDescriptor("MaskedTextViaInterface", STRING)
            override fun serialize(encoder: Encoder, value: TextId) = encoder.encodeString("***")
            override fun deserialize(decoder: Decoder): TextId = error("not decoded")
        }

        typealias MaskedAlias = MaskedText

        object NullableMaskedText : KSerializer<TextId?> {
            override val descriptor = PrimitiveSerialDescriptor("NullableMaskedText", STRING)
            override fun serialize(encoder: Encoder, value: TextId?) = encoder.encodeString("***")
            override fun deserialize(decoder: Decoder): TextId? = error("not decoded")
        }

        object ParamAsText : KSerializer<ModelParam<*, *>> {
            override val descriptor = PrimitiveSerialDescriptor("ParamAsText", STRING)
            override fun serialize(encoder: Encoder, value: ModelParam<*, *>) = encoder.encodeString("param")
            override fun deserialize(decoder: Decoder): ModelParam<*, *> = error("not decoded")
        }

        typealias TextKey = TextId

        object MaskedTextViaAlias : KSerializer<TextKey> {
            override val descriptor = PrimitiveSerialDescriptor("MaskedTextViaAlias", STRING)
            override fun serialize(encoder: Encoder, value: TextKey) = encoder.encodeString("***")
            override fun deserialize(decoder: Decoder): TextKey = error("not decoded")
        }
    """.trimIndent()

    fun probe(fields: String, fileAnnotations: String = "", body: String = "", extra: String = "") = listOfNotNull(
        fileAnnotations.trimIndent().ifEmpty { null },
        declarations,
        "",
        "@Serializable",
        "data class Params(",
        fields.trimIndent(),
        ") : UowParams<Params> {",
        body.trimIndent(),
        "}",
        extra.trimIndent(),
    ).joinToString("\n")

    fun compile(source: String) = KotlinCompilation().apply {
        sources = listOf(SourceFile.kotlin("Probe.kt", source))
        inheritClassPath = true
        jvmTarget = "21"
        compilerPluginRegistrars = listOf(SerializationComponentRegistrar(), UowParamsCompilerPluginRegistrar())
        verbose = false
        messageOutputStream = OutputStream.nullOutputStream()
    }.compile()

    fun String.lineOf(text: String) = lines().indexOfFirst { it.contains(text) } + 1

    fun JvmCompilationResult.errors() = messages.lines().filter { it.startsWith("e: ") }.map { line ->
        line.substringAfter("Probe.kt:")
    }

    fun noSerializer(idClass: String) = "The ModelParam id class '$idClass' has no serializer, and eva writes the " +
        "id with its class's serializer. Annotate the id class with @Serializable, or mark the type argument " +
        "@Contextual if the format registers a serializer for it."

    fun ignored(idClass: String) = "A serializer chosen for the ModelParam id at the field or in the file is not " +
        "used: eva writes the id with the serializer of the id class '$idClass'. Remove the choice from the type " +
        "argument or the file, and put a serializer the id needs on the id class."

    fun notFinal(idType: String) = "The ModelParam id type '$idType' is not a final, non-generic class, and eva " +
        "writes the id with the serializer of its run-time class. Declare the id with a final, non-generic class."

    should("compile model params whose id class has a serializer, and fields no serializer writes as params") {
        val result = compile(probe(
            fields = """
                val text: ModelParam<TextId, Probe<TextId>>,
                val shade: ModelParam<Shade, *>,
                val wired: ModelParam<WiredId, *>,
                val many: List<ModelParam<TextId, Probe<TextId>>?>,
                val aliased: Param<TextId>,
                val any: ModelParam<*, *>,
                val registered: ModelParam<@Contextual PlainId, Probe<PlainId>>,
                @Serializable val bare: ModelParam<@Serializable TextId, *>,
                @Serializable(with = Masked::class) val masked: ModelParam<PlainId, Probe<PlainId>>,
                val maskedElements: List<@Serializable(with = Masked::class) ModelParam<PlainId, *>>,
                @Transient val skipped: ModelParam<PlainId, *>? = null,
            """,
            body = """
                val getter: ModelParam<PlainId, *> get() = error("not written")
                val delegated: ModelParam<PlainId, *> by lazy { error("not written") }
            """,
            extra = """
                class Loose(val param: ModelParam<PlainId, *>)

                object WholeSerializer : KSerializer<Whole> {
                    override val descriptor = PrimitiveSerialDescriptor("Whole", STRING)
                    override fun serialize(encoder: Encoder, value: Whole) = encoder.encodeString("whole")
                    override fun deserialize(decoder: Decoder): Whole = error("not decoded")
                }

                @Serializable(with = WholeSerializer::class)
                data class Whole(val param: ModelParam<PlainId, *>)
            """,
        ))
        result.errors() shouldBe listOf<String>()
        result.exitCode shouldBe KotlinCompilation.ExitCode.OK
    }

    should("compile an id class without a serializer that the file marks contextual, by its name or an alias") {
        listOf(
            "@file:kotlinx.serialization.UseContextualSerialization(PlainId::class)",
            "@file:kotlinx.serialization.UseContextualSerialization(PlainKey::class)",
        ).forEach { fileAnnotation ->
            val result = compile(probe(
                fileAnnotations = fileAnnotation,
                fields = "val plain: ModelParam<PlainId, Probe<PlainId>>,",
            ))
            result.errors() shouldBe listOf<String>()
            result.exitCode shouldBe KotlinCompilation.ExitCode.OK
        }
    }

    should("compile a file serializer that does not write the id: one for a nullable id, one for the whole param") {
        listOf(
            "@file:kotlinx.serialization.UseSerializers(NullableMaskedText::class)" to
                "val text: ModelParam<TextId, *>,",
            "@file:kotlinx.serialization.UseSerializers(ParamAsText::class)" to "val plain: ModelParam<PlainId, *>,",
        ).forEach { (fileAnnotation, field) ->
            val result = compile(probe(fileAnnotations = fileAnnotation, fields = field))
            result.errors() shouldBe listOf<String>()
            result.exitCode shouldBe KotlinCompilation.ExitCode.OK
        }
    }

    should("refuse, at the property, a model param whose id class has no serializer") {
        val source = probe(
            fields = """
                val plain: ModelParam<PlainId, Probe<PlainId>>,
                val many: List<ModelParam<PlainId, *>>,
                val aliased: Param<PlainId>,
                val aliasedMany: List<Param<PlainId>>,
                val aliasedId: ModelParam<PlainKey, *>,
                val mapped: Map<String, ModelParam<PlainId, *>>,
            """,
            body = "var body: ModelParam<PlainId, *>? = null",
            extra = """
                @Wire
                data class WiredParams(val param: ModelParam<PlainId, *>)
            """,
        )
        val result = compile(source)
        val fields = listOf("val plain:", "val many:", "val aliased:", "val aliasedMany:", "val aliasedId:")
            .plus(listOf("val mapped:", "var body:"))
        result.errors() shouldBe fields.map { field -> "${source.lineOf(field)}:1 ${noSerializer("probe.PlainId")}" } +
            "${source.lineOf("class WiredParams")}:24 ${noSerializer("probe.PlainId")}"
        result.exitCode shouldBe KotlinCompilation.ExitCode.COMPILATION_ERROR
    }

    should("refuse a serializer chosen for the id at the field, since eva writes the id with its class's") {
        val source = probe(
            fields = """
                val masked: ModelParam<@Serializable(with = Masked::class) TextId, *>,
                val contextual: ModelParam<@Contextual TextId, Probe<TextId>>,
                val polymorphic: ModelParam<@Polymorphic TextId, *>,
            """,
        )
        compile(source).errors() shouldBe listOf("val masked:", "val contextual:", "val polymorphic:").map { field ->
            "${source.lineOf(field)}:1 ${ignored("probe.TextId")}"
        }
    }

    should("refuse a serializer chosen for the id in the file, by @UseSerializers or by @UseContextualSerialization") {
        listOf(
            "@file:kotlinx.serialization.UseSerializers(MaskedText::class)",
            "@file:kotlinx.serialization.UseSerializers(Masked::class, MaskedText::class)",
            "@file:kotlinx.serialization.UseSerializers(MaskedAlias::class)",
            "@file:kotlinx.serialization.UseSerializers(serializerClasses = [MaskedText::class])",
            "@file:kotlinx.serialization.UseSerializers(serializerClasses = arrayOf(MaskedText::class))",
            "@file:kotlinx.serialization.UseSerializers(MaskedTextViaBase::class)",
            "@file:kotlinx.serialization.UseSerializers(MaskedTextViaInterface::class)",
            "@file:kotlinx.serialization.UseSerializers(MaskedTextViaAlias::class)",
            "@file:kotlinx.serialization.UseContextualSerialization(TextId::class)",
            "@file:kotlinx.serialization.UseContextualSerialization(TextKey::class)",
        ).forEach { fileAnnotation ->
            val source = probe(fileAnnotations = fileAnnotation, fields = "val text: ModelParam<TextId, *>,")
            compile(source).errors() shouldBe listOf("${source.lineOf("val text:")}:1 ${ignored("probe.TextId")}")
        }
    }

    should("refuse an id type that is not a final, non-generic class, even one marked @Contextual") {
        val source = probe(
            fields = """
                val bare: ModelParam<ModelId<String>, *>,
                val open: ModelParam<OpenId, *>,
                val sealed: ModelParam<SealedId, *>,
                val generic: ModelParam<GenericId<Int>, *>,
                val contextualOpen: ModelParam<@Contextual OpenId, *>,
            """,
        )
        compile(source).errors() shouldBe listOf(
            "${source.lineOf("val bare:")}:1 ${notFinal("com.razz.eva.domain.ModelId")}",
            "${source.lineOf("val open:")}:1 ${notFinal("probe.OpenId")}",
            "${source.lineOf("val sealed:")}:1 ${notFinal("probe.SealedId")}",
            "${source.lineOf("val generic:")}:1 ${notFinal("probe.GenericId")}",
            "${source.lineOf("val contextualOpen:")}:1 ${notFinal("probe.OpenId")}",
        )
    }
})
