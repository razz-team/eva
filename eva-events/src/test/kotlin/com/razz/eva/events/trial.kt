package com.razz.eva.events

import com.razz.eva.domain.ModelEvent
import com.razz.eva.domain.ModelWithPrincipalEvent
import com.razz.eva.domain.Pin
import com.razz.eva.domain.VersionedEvent
import com.razz.eva.domain.Wire
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.EncodeDefault.Mode.NEVER
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** One event that is fine, two that are nothing to check, and one for each thing that can be wrong. */
@OptIn(ExperimentalSerializationApi::class)
sealed class TrialEvent : ModelEvent<WalletId> {

    override val modelName = "Trial"

    @Wire("Trial", Pin("11859602"))
    data class Opened(override val modelId: WalletId, val by: Clerk) : TrialEvent(), VersionedEvent<WalletId>

    data class NotVersioned(override val modelId: WalletId) : TrialEvent()

    /** Holds a type that hides something, and says itself how that type is written. */
    @Wire("Trial", Pin("c70b2912"))
    data class Served(
        override val modelId: WalletId,
        @Serializable(TraineeAsText::class) val by: Trainee,
        val from: @Serializable(TraineeAsText::class) Trainee,
    ) : TrialEvent(), VersionedEvent<WalletId>

    abstract class NobodyRaises : TrialEvent(), VersionedEvent<WalletId>

    sealed class Faulty : TrialEvent() {

        @Wire("Trial")
        data class Fresh(override val modelId: WalletId) : Faulty(), VersionedEvent<WalletId>

        @Wire("Trial", Pin("0badf00d"))
        data class Stale(override val modelId: WalletId, val count: Long) : Faulty(), VersionedEvent<WalletId>

        data class WithoutWire(override val modelId: WalletId) : Faulty(), VersionedEvent<WalletId>

        @Wire("Trial")
        data class WireOnly(override val modelId: WalletId) : Faulty()

        @Wire("Trial")
        data class KeptItsJson(override val modelId: WalletId, val token: String) :
            Faulty(), VersionedEvent<WalletId> {
            override fun integrationEvent() = buildJsonObject { }
        }

        @Wire("Trial")
        data class KeptItsName(override val modelId: WalletId) : Faulty(), VersionedEvent<WalletId> {
            override fun eventName() = "Kept"
        }

        @Wire("Trial")
        data class Hides(
            override val modelId: WalletId,
            @Transient val token: String = "",
        ) : Faulty(), VersionedEvent<WalletId>

        @Wire("Trial")
        data class HidesInside(
            override val modelId: WalletId,
            val files: Map<String, List<Attachment?>>,
        ) : Faulty(), VersionedEvent<WalletId>

        @Wire("Trial")
        data class HidesInCase(
            override val modelId: WalletId,
            val source: Source,
        ) : Faulty(), VersionedEvent<WalletId>

        @Wire("Trial")
        data class HidesInArray(
            override val modelId: WalletId,
            val files: Array<Attachment>,
        ) : Faulty(), VersionedEvent<WalletId>

        @Wire("Trial")
        data class NullTwice(
            override val modelId: WalletId,
            val answer: JsonElement?,
        ) : Faulty(), VersionedEvent<WalletId>

        @Wire("Trial")
        data class PrincipalTwice(
            override val modelId: WalletId,
            val principalId: String,
        ) : Faulty(), VersionedEvent<WalletId>, ModelWithPrincipalEvent<WalletId>

        @Wire("Trial")
        data class PrincipalByAlias(
            override val modelId: WalletId,
            @JsonNames("principalName") val actor: String,
        ) : Faulty(), VersionedEvent<WalletId>, ModelWithPrincipalEvent<WalletId>

        @Wire("Trial")
        data class OfAnything<T>(override val modelId: WalletId, val value: T) : Faulty(), VersionedEvent<WalletId>
    }
}

/** Parents that write the JSON or the name of all events below them. */
sealed class HandWrittenEvent : ModelEvent<WalletId> {
    override val modelName = "Trial"
    override fun integrationEvent() = buildJsonObject { put("by", "hand") }

    @Wire("Trial", Pin("cdca5126"))
    data class Forced(override val modelId: WalletId) : HandWrittenEvent(), VersionedEvent<WalletId> {
        override fun integrationEvent() = super<VersionedEvent>.integrationEvent()
    }
}

sealed interface NicknamedEvent : ModelEvent<WalletId> {
    override val modelName: String get() = "Trial"
    override fun eventName() = "Nick"

    @Wire("Trial")
    data class Nicknamed(override val modelId: WalletId) : NicknamedEvent, VersionedEvent<WalletId>
}

/** A parent whose properties are published with those of its events. */
@Serializable
sealed class RegionalEvent : ModelEvent<WalletId> {
    override val modelName = "Trial"

    @Wire("Trial", Pin("f22c63d2"))
    data class InEurope(
        override val modelId: WalletId,
        val country: String,
    ) : RegionalEvent(), VersionedEvent<WalletId>

    /** Not versioned, so what it hides is nobody's business. */
    @Serializable
    data class InSecret(
        override val modelId: WalletId,
        @Transient val country: String = "",
    ) : RegionalEvent()
}

@Serializable
sealed class CountingEvent : ModelEvent<WalletId> {
    override val modelName = "Trial"

    @Transient
    private val counter: Long = 0

    @Wire("Trial")
    data class Counted(override val modelId: WalletId) : CountingEvent(), VersionedEvent<WalletId>
}

/** Is written by hand, so what its properties are annotated with does not matter. */
@Serializable(ClerkAsText::class)
data class Clerk(val name: String, @Transient val phone: String = "")

object ClerkAsText : KSerializer<Clerk> {
    override val descriptor = PrimitiveSerialDescriptor("Clerk", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Clerk) = encoder.encodeString("${value.name}/${value.phone}")
    override fun deserialize(decoder: Decoder) =
        decoder.decodeString().split("/").let { (name, phone) -> Clerk(name, phone) }
}

@Serializable
data class Trainee(val name: String, @Transient val phone: String = "")

object TraineeAsText : KSerializer<Trainee> {
    override val descriptor = ClerkAsText.descriptor
    override fun serialize(encoder: Encoder, value: Trainee) =
        ClerkAsText.serialize(encoder, Clerk(value.name, value.phone))

    override fun deserialize(decoder: Decoder) = ClerkAsText.deserialize(decoder).let { Trainee(it.name, it.phone) }
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Attachment(val name: String, @EncodeDefault(NEVER) val size: Long = 0)

@Serializable
sealed interface Source {

    @Serializable
    data class Upload(val name: String, @Transient val content: String = "") : Source
}

@JvmInline
@Wire("Trial")
value class JustAnId(override val modelId: WalletId) : VersionedEvent<WalletId> {
    override val modelName: String get() = "Trial"
}

@Wire("Trial")
@Serializable(IdAsText::class)
data class AsText(override val modelId: WalletId) : VersionedEvent<WalletId> {
    override val modelName: String get() = "Trial"
}

object IdAsText : KSerializer<AsText> {
    override val descriptor = PrimitiveSerialDescriptor("IdAsText", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: AsText) = encoder.encodeString(value.modelId.stringValue())
    override fun deserialize(decoder: Decoder) = AsText(WalletId(UUID.fromString(decoder.decodeString())))
}

object Elsewhere {
    @Wire("Trial", Pin("daef32ee"))
    data class Opened(override val modelId: WalletId) : VersionedEvent<WalletId> {
        override val modelName: String get() = "Trial"
    }
}
