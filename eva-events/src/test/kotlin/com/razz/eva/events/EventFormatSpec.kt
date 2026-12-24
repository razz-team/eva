package com.razz.eva.events

import com.razz.eva.events.TrialEvent.Faulty
import com.razz.eva.events.TrialEvent.Opened
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class EventFormatSpec : FunSpec({

    val events = walletFormat

    test("events that are fine, not versioned or never raised pass") {
        shouldNotThrowAny {
            events.check(listOf(Opened::class, TrialEvent.NotVersioned::class, TrialEvent.NobodyRaises::class))
            events.check(listOf(First.Deposited::class, Closed::class, Frozen::class, WalletEvent::class))
            events.check(listOf())
        }
    }

    test("everything that is wrong below a sealed type is said at once") {
        val failure = shouldThrow<IllegalStateException> { events.check(listOf(TrialEvent::class)) }.message
        val problems = failure.shouldNotBeNull().lines().filterNot { it.startsWith("    ") }

        val lost = "and a reader would take its default for the value: only a getter can stay out of the JSON"
        problems.first() shouldBe "These events cannot be published:"
        problems.drop(1) shouldContainExactlyInAnyOrder listOf(
            """Trial.Fresh: it has no pin yet, add Pin("8ba1651a")""",
            "Trial.Stale: its JSON is not what the last pin says.",
            "com.razz.eva.events.TrialEvent\$Faulty\$WithoutWire: it is a VersionedEvent without @Wire",
            "Trial.WireOnly: it has @Wire and is no VersionedEvent, so it would lose its version",
            "Trial.KeptItsJson: it still has an integrationEvent(), which is not what is published: delete it",
            "Trial.KeptItsName: it has an eventName() of its own, and readers find it by the name of its class",
            "Trial.Hides: Hides.token is @Transient, $lost",
            "Trial.HidesInside: Attachment.size is @EncodeDefault(NEVER), $lost",
            "Trial.HidesInCase: Upload.content is @Transient, $lost",
            "Trial.HidesInArray: Attachment.size is @EncodeDefault(NEVER), $lost",
            "Trial.NullTwice: answer is nullable around something that can be null itself, and a reader cannot tell " +
                "the two apart",
            "Trial.PrincipalTwice: [principalId] is where the principal's own fields go",
            "Trial.PrincipalByAlias: [principalName] is where the principal's own fields go",
            "Trial.OfAnything: it has no serializer: it is generic, or its module is built without the serialization " +
                "plugin",
        )
        failure shouldContain """Never deployed: replace the last pin with Pin("023ed84b")"""
    }

    test("below a parent that writes the JSON of its events, a versioned one has to override it, and may") {
        shouldNotThrowAny { events.check(listOf(HandWrittenEvent::class)) }
        published(HandWrittenEvent.Forced(walletId)).payload.toString() shouldBe """{"modelId":"${walletId.id}"}"""
    }

    test("a name that a parent gives its events is not the name of the class either") {
        shouldThrow<IllegalStateException> { events.check(listOf(NicknamedEvent::class)) }.message shouldContain
            "Trial.Nicknamed: it has an eventName() of its own"
    }

    test("a parent's hidden property counts, also a private one, and that of a sibling does not") {
        shouldThrow<IllegalStateException> { events.check(listOf(CountingEvent::class)) }.message shouldContain
            "Trial.Counted: Counted.counter is @Transient"
        shouldNotThrowAny { events.check(listOf(RegionalEvent::class)) }
    }

    test("an event that is no JSON object is refused") {
        shouldThrow<IllegalStateException> { events.check(listOf(JustAnId::class, AsText::class)) }.message shouldBe
            "These events cannot be published:\nTrial.JustAnId: it is not written as a JSON object\n" +
            "Trial.AsText: it is not written as a JSON object"
    }

    test("two classes with one name are refused, because a reader would take one for the other") {
        val failure = shouldThrow<IllegalStateException> {
            events.check(listOf(Opened::class, Elsewhere.Opened::class, First.Deposited::class))
        }
        failure.message shouldBe "These events cannot be published:\n" +
            "Trial.Opened: more than one class has this name, com.razz.eva.events.TrialEvent\$Opened and " +
            "com.razz.eva.events.Elsewhere\$Opened"
    }

    test("the check uses the serializers of the format") {
        shouldNotThrowAny { events.check(listOf(Frozen::class)) }
        shouldThrow<IllegalStateException> { epochFormat.check(listOf(Frozen::class)) }.message shouldContain
            """replace the last pin with Pin("28059d39")"""
    }

    test("a consumer takes the names from the class, which checks it") {
        events.modelName<First.Deposited>() shouldBe IntegrationModelEvent.ModelName("Wallet")
        events.eventName<First.Deposited>() shouldBe IntegrationModelEvent.EventName("Deposited")
        shouldThrow<IllegalStateException> { events.eventName<Faulty.Fresh>() }
        shouldThrow<IllegalStateException> { events.modelName<Faulty.Fresh>() }
    }

    test("a reader whose own pins are wrong does not read") {
        shouldThrow<IllegalStateException> { published(First.Deposited(walletId, 5)).read<Faulty.Fresh>(events) }
    }
})
