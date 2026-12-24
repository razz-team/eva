package com.razz.eva.events

import com.razz.eva.domain.ModelEvent
import com.razz.eva.domain.Pin
import com.razz.eva.domain.Wire
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.Instant

class UowEventSpec : FunSpec({

    test("an event is published with its names, its ids and the time of its unit of work") {
        val uowEvent = uowEventOf(Imported(walletId, "bank", "secret"), First.Deposited(walletId, 5))
        val (imported, deposited) = uowEvent.integrationEvents
        val (importedId, depositedId) = uowEvent.modelEvents.map { (id, _) -> id.uuidValue() }

        imported.id.toUUID() shouldBe importedId
        imported.eventName.toString() shouldBe "Imported"
        deposited.id.toUUID() shouldBe depositedId
        deposited.eventName.toString() shouldBe "Deposited"
        listOf(imported, deposited).forEach { event ->
            event.modelName.toString() shouldBe "Wallet"
            event.modelId.stringValue() shouldBe walletId.stringValue()
            event.uowId.toUUID() shouldBe uowEvent.id.uuidValue()
            event.occurredAt shouldBe Instant.EPOCH
        }
    }

    test("an event that is not versioned keeps the JSON it writes, and has no version") {
        val imported = published(Imported(walletId, "bank", "secret"))

        imported.payload.toString() shouldBe """{"source":"bank"}"""
        imported.version shouldBe null
    }

    test("its own fields still win over the principal's") {
        published(Reassigned(walletId)).payload.toString() shouldBe
            """{"principalId":"teller-1","principalName":"its own","principalContext":{"desk":"5"},"to":"someone"}"""
    }

    test("a versioned event publishes all its properties, defaults included") {
        val deposited = published(NoteRemoved.Deposited(walletId, 5))

        deposited.payload.toString() shouldBe """{"modelId":"${walletId.id}","amount":5,"fee":0}"""
        deposited.version.toString() shouldBe "3 535e62d3"
        published(FeeAdded.Deposited(walletId, 5)).version.toString() shouldBe "2 acdff2cb 80e9cdc8"
    }

    test("a versioned event needs a format, and no other event does") {
        val unversioned = uowEventOf(Imported(walletId, "bank", "secret"), Reassigned(walletId), format = null)
        unversioned.integrationEvents.size shouldBe 2
        shouldThrow<IllegalStateException> {
            uowEventOf(First.Deposited(walletId, 5), format = null).integrationEvents
        }.message shouldBe "Deposited is a versioned event: Persisting needs the EventFormat of the service"
    }

    test("a versioned event has the principal in front") {
        published(Closed(walletId, "empty")).payload.toString() shouldBe
            """{"principalId":"teller-1","principalName":"TELLER","principalContext":{"desk":"5"},""" +
            """"modelId":"${walletId.id}","reason":"empty"}"""
    }

    test("contextual types are written by the format's own serializers, whose shape has to be pinned") {
        val frozen = Frozen(walletId, Instant.EPOCH)

        published(frozen).payload["until"].toString() shouldBe """"1970-01-01T00:00:00.000Z""""
        shouldThrow<IllegalStateException> { uowEventOf(frozen, format = epochFormat).integrationEvents }
            .message shouldContain """Wallet.Frozen: its JSON is not what the last pin says"""
    }

    test("a versioned event whose model has another name is not published") {
        shouldThrow<IllegalStateException> { published(Misnamed(walletId)) }.message shouldBe
            "Purse.Misnamed has the modelName Wallet: @Wire has to say the same"
    }

    test("events are written when they are asked for, so a repository that does not need them never fails on one") {
        val uowEvent = uowEventOf(Misnamed(walletId))

        uowEvent.modelEvents.size shouldBe 1
        uowEvent.toString() shouldContain "eventFormat=EventFormat)"
        shouldThrow<IllegalStateException> { uowEvent.integrationEvents }
    }

    test("an event with @Wire that is no VersionedEvent is not published") {
        shouldThrow<IllegalStateException> { published(WireOnly(walletId)) }.message shouldBe
            "Wallet.WireOnly: it has @Wire and is no VersionedEvent, so it would lose its version"
    }

    test("a versioned event does not give its JSON away without its version") {
        val deposited: ModelEvent<*> = First.Deposited(walletId, 5)

        shouldThrow<UnsupportedOperationException> { deposited.integrationEvent() }.message shouldBe
            "Deposited is a versioned event: UowEvent.integrationEvents has its JSON together with its version"
    }
})

@Wire("Purse", Pin("389bd83d"))
private data class Misnamed(override val modelId: WalletId) : WalletEvent()

@Wire("Wallet")
private data class WireOnly(override val modelId: WalletId) : ModelEvent<WalletId> {
    override val modelName = "Wallet"
}
