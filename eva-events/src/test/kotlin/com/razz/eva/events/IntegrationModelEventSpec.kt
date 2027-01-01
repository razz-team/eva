package com.razz.eva.events

import com.razz.eva.domain.VersionedEvent
import com.razz.eva.events.IntegrationModelEvent.EventName
import com.razz.eva.events.IntegrationModelEvent.ModelName
import com.razz.eva.events.UnreadableEventException.IncompleteException
import com.razz.eva.events.UnreadableEventException.MalformedException
import com.razz.eva.events.UnreadableEventException.NotVersionedException
import com.razz.eva.events.UnreadableEventException.RepinnedException
import com.razz.eva.events.UnreadableEventException.TooNewException
import com.razz.eva.events.UnreadableEventException.TooOldException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.time.Instant

private inline fun <reified E : VersionedEvent<*>> IntegrationModelEvent.read(): E? = read<E>(walletFormat)

private fun IntegrationModelEvent.with(vararg fields: Pair<String, JsonPrimitive>) =
    copy(payload = JsonObject(payload + fields))

class IntegrationModelEventSpec : FunSpec({

    val first = published(First.Deposited(walletId, 5, "hi"))
    val feeAdded = published(FeeAdded.Deposited(walletId, 5, "hi", 1))
    val noteRemoved = published(NoteRemoved.Deposited(walletId, 5, 1))
    val inCents = published(InCents.Deposited(walletId, 500, 100))

    test("an event comes back as it was") {
        first.read<First.Deposited>() shouldBe First.Deposited(walletId, 5, "hi")
        feeAdded.read<FeeAdded.Deposited>() shouldBe FeeAdded.Deposited(walletId, 5, "hi", 1)
        noteRemoved.read<NoteRemoved.Deposited>() shouldBe NoteRemoved.Deposited(walletId, 5, 1)
        inCents.read<InCents.Deposited>() shouldBe InCents.Deposited(walletId, 500, 100)
        published(Closed(walletId, "empty")).read<Closed>() shouldBe Closed(walletId, "empty")
        published(Frozen(walletId, Instant.EPOCH)).read<Frozen>() shouldBe Frozen(walletId, Instant.EPOCH)
    }

    test("so does one with object keys, unsigned numbers, a sealed type, an enum, JSON and a type inside itself") {
        val split = Split(
            modelId = walletId,
            shares = mapOf(Point(1, 2) to 3, Point(4, 5) to 6),
            total = ULong.MAX_VALUE,
            method = Method.Card("4242"),
            rail = Rail.INSTANT,
            extra = JsonObject(mapOf("note" to JsonNull)),
            tree = Tree("root", listOf(Tree("leaf", listOf()))),
        )
        published(split).read<Split>() shouldBe split
        published(split.copy(method = Method.Cash, rail = null)).read<Split>() shouldBe
            split.copy(method = Method.Cash, rail = null)
    }

    test("versions with a compatible change read each other") {
        first.read<FeeAdded.Deposited>() shouldBe FeeAdded.Deposited(walletId, 5, "hi", 0)
        feeAdded.read<First.Deposited>() shouldBe First.Deposited(walletId, 5, "hi")
    }

    test("a widened event reads all that is older, and older readers refuse it") {
        first.read<NoteRemoved.Deposited>() shouldBe NoteRemoved.Deposited(walletId, 5, 0)
        feeAdded.read<NoteRemoved.Deposited>() shouldBe NoteRemoved.Deposited(walletId, 5, 1)
        shouldThrow<TooNewException> { noteRemoved.read<FeeAdded.Deposited>() }.message shouldBe
            "Wallet.Deposited [${noteRemoved.id}] was written as version 3, readable since 3, and this reader knows " +
            "2: deploy the reader"
        shouldThrow<TooNewException> { noteRemoved.read<First.Deposited>() }
    }

    test("neither side of a break reads the other, also when the JSON is the same") {
        shouldThrow<TooNewException> { inCents.read<NoteRemoved.Deposited>() }
        shouldThrow<TooOldException> { noteRemoved.read<InCents.Deposited>() }.message shouldBe
            "Wallet.Deposited [${noteRemoved.id}] was written as version 3, and this reader understands 4 and later"
        shouldThrow<TooOldException> { first.read<InCents.Deposited>() }
    }

    test("a pin that was replaced after it was deployed is refused on both sides, also after the next pin") {
        shouldThrow<RepinnedException> { feeAdded.read<TipAdded.Deposited>() }.message shouldBe
            "Wallet.Deposited [${feeAdded.id}] was written as version 2, and the pins of its writer are not those of " +
            "this reader, which knows 2: a pin was replaced or removed after it was deployed"
        shouldThrow<RepinnedException> { feeAdded.read<TipAndFee.Deposited>() }
        shouldThrow<RepinnedException> { published(TipAdded.Deposited(walletId, 5)).read<FeeAdded.Deposited>() }
        shouldThrow<RepinnedException> { published(TipAndFee.Deposited(walletId, 5)).read<FeeAdded.Deposited>() }
        first.read<TipAdded.Deposited>() shouldBe TipAdded.Deposited(walletId, 5, "hi", 0)
        published(TipAndFee.Deposited(walletId, 5)).read<First.Deposited>() shouldBe First.Deposited(walletId, 5)
    }

    test("a field that was removed without a mark does not turn into its default") {
        val noteLost = published(NoteLost.Deposited(walletId, 5, 1))

        shouldThrow<IncompleteException> { noteLost.read<FeeAdded.Deposited>() }.message shouldBe
            "Wallet.Deposited [${noteLost.id}] was written as version 3 without note, which this reader knows: a " +
            "field can only be removed with a WIDENING pin"
        shouldThrow<IncompleteException> { noteLost.read<First.Deposited>() }
    }

    test("a field that was added without a default and without a mark is an error that names it") {
        shouldThrow<MalformedException> { first.read<SourceAdded.Deposited>() }.message shouldBe
            "Wallet.Deposited [${first.id}] was written as version 1 and cannot be read as version 3: it lacks [source]"
    }

    test("a field that is missing deeper down does not turn into its default either") {
        val tagged = published(Tagged(walletId, listOf(WalletTag("a", "A"), WalletTag("b", "B"))))
        val tags = tagged.payload.getValue("tags").jsonArray
        val withoutLabel = JsonArray(listOf(tags[0], JsonObject(tags[1].jsonObject - "label")))
        val incomplete = tagged.copy(payload = JsonObject(tagged.payload + ("tags" to withoutLabel)))

        shouldThrow<IncompleteException> { incomplete.read<Tagged>() }
            .message shouldBe "Wallet.Tagged [${tagged.id}] was written as version 1 without tags[].label, which " +
            "this reader knows: a field can only be removed with a WIDENING pin"
    }

    test("the keys of a map are data: they are neither compared nor told") {
        val noon = Instant.parse("2026-12-24T12:00:00Z")
        val rated = Rated(walletId, rates = mapOf(noon to 5), tags = mapOf("private" to WalletTag("a")))
        val short = uowEventOf(rated, format = shortFormat).integrationEvents.single()

        short.payload.toString() shouldContain "2026-12-24T12:00:00Z"
        short.read<Rated>() shouldBe rated
        published(rated).read<Rated>(shortFormat) shouldBe rated
        val withoutLabel = buildJsonObject { putJsonObject("private") { put("name", "a") } }
        val incomplete = short.copy(payload = JsonObject(short.payload + ("tags" to withoutLabel)))
        shouldThrow<IncompleteException> { incomplete.read<Rated>() }.message shouldContain "without tags[].label,"
    }

    test("a reader passes over fields it does not know") {
        first.with("mood" to JsonPrimitive("good")).read<First.Deposited>() shouldBe First.Deposited(walletId, 5, "hi")
    }

    test("another event is nothing to read, whatever it looks like") {
        val broken = first.copy(payload = JsonObject(mapOf()), version = null)

        broken.copy(eventName = EventName("Withdrawn")).read<First.Deposited>() shouldBe null
        broken.copy(modelName = ModelName("Purse")).read<First.Deposited>() shouldBe null
    }

    test("an event without a version is refused") {
        shouldThrow<NotVersionedException> { first.copy(version = null).read<First.Deposited>() }.message shouldBe
            "Wallet.Deposited [${first.id}] has no version: it is older than the event's first pin, or its consumer " +
            "did not pass the version on"
    }

    context("an event that does not match its version is refused with where it failed and none of its data") {
        fun refusal(event: IntegrationModelEvent, read: IntegrationModelEvent.() -> Any?): MalformedException {
            val malformed = shouldThrow<MalformedException> { event.with("note" to JsonPrimitive("private")).read() }
            malformed.stackTraceToString() shouldNotContain "private"
            return malformed
        }

        test("a number is a text") {
            refusal(first.with("amount" to JsonPrimitive("private"))) { read<First.Deposited>() }.message shouldBe
                "Wallet.Deposited [${first.id}] was written as version 1 and cannot be read as version 1: " +
                "kotlinx.serialization.json.JsonDecodingException"
        }

        test("a value is null") {
            refusal(first.with("amount" to JsonNull)) { read<First.Deposited>() }
        }

        test("a serializer does not take it") {
            refusal(first.with("modelId" to JsonPrimitive("private"))) { read<First.Deposited>() }.message shouldEndWith
                ": java.lang.IllegalArgumentException"
        }

        test("a check of the event itself fails") {
            val renamed = published(Renamed(walletId, old = "private", new = "b"))
                .with("new" to JsonPrimitive("private"))
            val malformed = refusal(renamed) { read<Renamed>() }

            malformed.message shouldEndWith ": java.lang.IllegalStateException"
            malformed.stackTrace.first().className shouldBe Renamed::class.java.name
        }
    }

    test("a field of its own version that is missing is an error that names it") {
        val withoutAmount = first.copy(payload = JsonObject(first.payload - "amount"))

        shouldThrow<IncompleteException> { withoutAmount.read<First.Deposited>() }
            .message shouldContain "without amount,"
    }

    test("the text of an event has its version and not its payload") {
        first.toString() shouldBe "PersistedModelEvent(id=${first.id}, eventName=Deposited, uowId=${first.uowId}, " +
            "modelId=${walletId.stringValue()}, modelName=Wallet, occurredAt=1970-01-01T00:00:00Z, " +
            "version=1 acdff2cb)"
    }
})
