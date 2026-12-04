package com.razz.eva.uow.params.kotlinx

import com.razz.eva.domain.Employee
import com.razz.eva.domain.EmployeeId
import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelId
import com.razz.eva.domain.ModelState
import com.razz.eva.uow.ModelParam
import com.razz.eva.uow.ModelParam.Factory.idModelParam
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.Contextual
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind.STRING
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule
import java.util.UUID

class ModelParamSerializationSpec : ShouldSpec({

    val serializer = KotlinxParamsSerializer()

    should("write each model param as its id, in the form the id's own serializer writes") {
        val uuid = UUID.fromString("0b1e8f7e-3c2a-4d8e-9a51-6f0c2d7b4e13")
        val employee = UUID.fromString("5d6c7b8a-1f2e-4a3b-8c9d-0e1f2a3b4c5d")
        val params = WireParams(
            uuid = param(UuidId(uuid)),
            text = param(TextId("t-1")),
            seq = param(SeqId(42)),
            employee = param(EmployeeId(employee)),
            masked = param(MaskedId("4111111111111111")),
            hidden = param(HiddenId("h-1")),
            missing = null,
            present = param(SeqId(7)),
            many = listOf(param(SeqId(1)), param(SeqId(2))),
        )
        serializer.serialize(params) shouldBe
            """{"uuid":"0b1e8f7e-3c2a-4d8e-9a51-6f0c2d7b4e13","text":"t-1","seq":42,""" +
            """"employee":{"id":"5d6c7b8a-1f2e-4a3b-8c9d-0e1f2a3b4c5d"},"masked":"***","hidden":"h-1",""" +
            """"missing":null,"present":7,"many":[1,2]}"""
    }

    should("describe a model param field as contextual, under its own name") {
        val descriptor = AnyParams.serializer().descriptor.getElementDescriptor(0)
        descriptor.kind shouldBe SerialKind.CONTEXTUAL
        descriptor.serialName shouldBe "com.razz.eva.uow.ModelParam"
    }

    should("write an enum id whose entry has a body with the enum's serializer") {
        serializer.serialize(AnyParams(param(Shade.DARK))) shouldBe """{"any":"DARK"}"""
    }

    should("write a serializable id class with its own serializer, not one the format registers for it") {
        val json = Json {
            serializersModule = SerializersModule { contextual(TextId::class, TextIdAsText) }
        }
        KotlinxParamsSerializer(json).serialize(AnyParams(param(TextId("t-1")))) shouldBe """{"any":"t-1"}"""
    }

    should("write a model param typed with star projections as its id") {
        val params = AnyParams(param(SeqId(42)))
        serializer.serialize(params) shouldBe """{"any":42}"""
    }

    should("write an id class that has only a contextual serializer with the one the format registers") {
        val json = Json {
            serializersModule = SerializersModule { contextual(PlainId::class, PlainIdAsText) }
        }
        val params = AnyParams(param(PlainId("p-1")))
        KotlinxParamsSerializer(json).serialize(params) shouldBe """{"any":"plain:p-1"}"""
    }

    should("fail to write a model param whose id class has no serializer") {
        val params = AnyParams(param(PlainId("p-1")))
        val ex = shouldThrow<SerializationException> { serializer.serialize(params) }
        ex.message shouldBe "ModelParam cannot write its id: com.razz.eva.uow.params.kotlinx.PlainId has no serializer"
    }
})

private fun <MID : ModelId<out Comparable<*>>, M : Model<MID, *>> param(id: MID): ModelParam<MID, M> =
    idModelParam(id) { error("not loaded") }

@Serializable
@JvmInline
internal value class UuidId(override val id: @Contextual UUID) : ModelId<UUID>

@Serializable
@JvmInline
internal value class TextId(override val id: String) : ModelId<String>

@Serializable
@JvmInline
internal value class SeqId(override val id: Long) : ModelId<Long>

@Serializable(with = MaskedId.Masking::class)
internal data class MaskedId(override val id: String) : ModelId<String> {

    object Masking : KSerializer<MaskedId> {
        override val descriptor = PrimitiveSerialDescriptor("MaskedId", STRING)
        override fun serialize(encoder: Encoder, value: MaskedId) = encoder.encodeString("***")
        override fun deserialize(decoder: Decoder): MaskedId = error("not decoded")
    }
}

@Serializable
@JvmInline
private value class HiddenId(override val id: String) : ModelId<String>

internal abstract class Probe<ID : ModelId<out Comparable<*>>>(id: ID, state: ModelState<ID, Nothing>) :
    Model<ID, Nothing>(id, state)

private abstract class HiddenProbe(id: HiddenId, state: ModelState<HiddenId, Nothing>) :
    Model<HiddenId, Nothing>(id, state)

@Serializable
internal enum class Shade : ModelId<Shade> {
    LIGHT,
    DARK { override fun toString() = "dark" },
    ;

    override val id: Shade = this
}

private object TextIdAsText : KSerializer<TextId> {
    override val descriptor = PrimitiveSerialDescriptor("TextIdAsText", STRING)
    override fun serialize(encoder: Encoder, value: TextId) = encoder.encodeString("registered:${value.id}")
    override fun deserialize(decoder: Decoder): TextId = error("not decoded")
}

private data class PlainId(override val id: String) : ModelId<String>

private object PlainIdAsText : KSerializer<PlainId> {
    override val descriptor = PrimitiveSerialDescriptor("PlainId", STRING)
    override fun serialize(encoder: Encoder, value: PlainId) = encoder.encodeString("plain:${value.id}")
    override fun deserialize(decoder: Decoder): PlainId = error("not decoded")
}

@Serializable
private data class AnyParams(val any: ModelParam<*, *>) : UowParams<AnyParams> {
    override fun serialization() = serializer()
}

@Serializable
private data class WireParams(
    val uuid: ModelParam<UuidId, @Contextual Probe<UuidId>>,
    val text: ModelParam<TextId, Probe<TextId>>,
    val seq: ModelParam<SeqId, Probe<SeqId>>,
    val employee: ModelParam<EmployeeId, Employee>,
    val masked: ModelParam<MaskedId, Probe<MaskedId>>,
    val hidden: ModelParam<HiddenId, HiddenProbe>,
    val missing: ModelParam<SeqId, Probe<SeqId>>?,
    val present: ModelParam<SeqId, Probe<SeqId>>?,
    val many: List<ModelParam<SeqId, Probe<SeqId>>>,
) : UowParams<WireParams> {
    override fun serialization() = serializer()
}
