package com.razz.eva.events

import com.razz.eva.domain.ModelEvent
import com.razz.eva.domain.ModelId
import com.razz.eva.domain.ModelWithPrincipalEvent
import com.razz.eva.domain.Pin
import com.razz.eva.domain.Pin.Mark.BREAKING
import com.razz.eva.domain.Pin.Mark.WIDENING
import com.razz.eva.domain.Principal
import com.razz.eva.domain.VersionedEvent
import com.razz.eva.domain.Wire
import com.razz.eva.events.UowEvent.ModelEventId
import com.razz.eva.events.UowEvent.UowName
import com.razz.eva.serialization.json.JsonFormat
import com.razz.eva.serialization.json.UuidSerializer
import kotlinx.serialization.Contextual
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.contextual
import java.time.Instant
import java.util.UUID

@JvmInline
@Serializable
value class WalletId(override val id: @Contextual UUID) : ModelId<UUID>

val walletId = WalletId(UUID.fromString("00000000-0000-0001-0000-000000000002"))

abstract class WalletEvent : VersionedEvent<WalletId> {
    override val modelName = "Wallet"
}

/** One event as services know it that were deployed at different times: this one first, the ones below later. */
object First {
    @Wire("Wallet", Pin("acdff2cb"))
    data class Deposited(
        override val modelId: WalletId,
        val amount: Long,
        val note: String = "none",
    ) : WalletEvent()
}

object FeeAdded {
    @Wire("Wallet", Pin("acdff2cb"), Pin("80e9cdc8"))
    data class Deposited(
        override val modelId: WalletId,
        val amount: Long,
        val note: String = "none",
        val fee: Long = 0,
    ) : WalletEvent()
}

object NoteRemoved {
    @Wire("Wallet", Pin("acdff2cb"), Pin("80e9cdc8"), Pin("535e62d3", WIDENING))
    data class Deposited(override val modelId: WalletId, val amount: Long, val fee: Long = 0) : WalletEvent()
}

/** The same JSON as before, and the amount is in cents now. */
object InCents {
    @Wire("Wallet", Pin("acdff2cb"), Pin("80e9cdc8"), Pin("535e62d3", WIDENING), Pin("c98d5aa1", BREAKING))
    data class Deposited(override val modelId: WalletId, val amount: Long, val fee: Long = 0) : WalletEvent()
}

/** [NoteRemoved], whose author did not say so. */
object NoteLost {
    @Wire("Wallet", Pin("acdff2cb"), Pin("80e9cdc8"), Pin("42516bd1"))
    data class Deposited(override val modelId: WalletId, val amount: Long, val fee: Long = 0) : WalletEvent()
}

/** Has another second version than [FeeAdded], which was deployed before this one replaced its pin. */
object TipAdded {
    @Wire("Wallet", Pin("acdff2cb"), Pin("b01a0f4f"))
    data class Deposited(
        override val modelId: WalletId,
        val amount: Long,
        val note: String = "none",
        val tip: Long = 0,
    ) : WalletEvent()
}

/** Goes on from [TipAdded], so its pins are not those of [FeeAdded] although it has the same fields. */
object TipAndFee {
    @Wire("Wallet", Pin("acdff2cb"), Pin("b01a0f4f"), Pin("d5162c89"))
    data class Deposited(
        override val modelId: WalletId,
        val amount: Long,
        val note: String = "none",
        val fee: Long = 0,
        val tip: Long = 0,
    ) : WalletEvent()
}

/** Has a new field without a default, whose author did not say so. */
object SourceAdded {
    @Wire("Wallet", Pin("acdff2cb"), Pin("80e9cdc8"), Pin("bdc2b869"))
    data class Deposited(
        override val modelId: WalletId,
        val amount: Long,
        val source: String,
        val note: String = "none",
        val fee: Long = 0,
    ) : WalletEvent()
}

@Wire("Wallet", Pin("be1cf5eb"))
data class Closed(
    override val modelId: WalletId,
    val reason: String,
) : WalletEvent(), ModelWithPrincipalEvent<WalletId>

@Wire("Wallet", Pin("bc3b8d75"))
data class Frozen(override val modelId: WalletId, val until: @Contextual Instant) : WalletEvent()

@Wire("Wallet", Pin("230d1837"))
data class Renamed(override val modelId: WalletId, val old: String, val new: String) : WalletEvent() {
    init {
        check(old != new) { "Same name" }
    }
}

@Serializable
data class WalletTag(val name: String, val label: String = "none")

@Wire("Wallet", Pin("0d20d5ac"))
data class Tagged(override val modelId: WalletId, val tags: List<WalletTag>) : WalletEvent()

@Wire("Wallet", Pin("3af63d38"))
data class Split(
    override val modelId: WalletId,
    val shares: Map<Point, Long>,
    val total: ULong,
    val method: Method,
    val rail: Rail?,
    val extra: JsonObject,
    val tree: Tree,
) : WalletEvent()

@Wire("Wallet", Pin("2d9b9172"))
data class Rated(
    override val modelId: WalletId,
    val rates: Map<@Contextual Instant, Long>,
    val tags: Map<String, WalletTag>,
) : WalletEvent()

/** Not versioned: writes its JSON by hand, and leaves the token out of it. */
data class Imported(
    override val modelId: WalletId,
    val source: String,
    val token: String,
) : ModelEvent<WalletId> {
    override val modelName = "Wallet"
    override fun integrationEvent() = buildJsonObject { put("source", source) }
}

data class Reassigned(override val modelId: WalletId) : ModelWithPrincipalEvent<WalletId> {
    override val modelName = "Wallet"
    override fun integrationEvent() = buildJsonObject {
        put("principalName", "its own")
        put("to", "someone")
    }
}

object EpochSeconds : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("EpochSeconds", PrimitiveKind.LONG)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeLong(value.epochSecond)
    override fun deserialize(decoder: Decoder): Instant = Instant.ofEpochSecond(decoder.decodeLong())
}

val walletFormat = EventFormat(JsonFormat.json.serializersModule)

val epochFormat = EventFormat(
    SerializersModule {
        contextual(EpochSeconds)
        contextual(UuidSerializer)
    },
)

/** Has the name of eva's own serializer and writes no milliseconds. */
object ShortInstant : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("Instant", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): Instant = Instant.parse(decoder.decodeString())
}

val shortFormat = EventFormat(
    SerializersModule {
        contextual(ShortInstant)
        contextual(UuidSerializer)
    },
)

private object Teller : Principal<String> {
    override val id = Principal.Id("teller-1")
    override val name = Principal.Name("TELLER")
    override fun context() = mapOf("desk" to "5")
}

fun uowEventOf(vararg events: ModelEvent<*>, format: EventFormat? = walletFormat) = UowEvent(
    id = UowEvent.Id.random(),
    uowName = UowName("WalletUow"),
    principal = Teller,
    modelEvents = events.map { ModelEventId.random() to it },
    idempotencyKey = null,
    params = "{}",
    occurredAt = Instant.EPOCH,
    eventFormat = format,
)

fun published(event: ModelEvent<*>): IntegrationModelEvent = uowEventOf(event).integrationEvents.single()
