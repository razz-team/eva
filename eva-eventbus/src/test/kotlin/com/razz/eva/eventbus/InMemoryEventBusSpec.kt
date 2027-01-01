package com.razz.eva.eventbus

import com.razz.eva.IdempotencyKey
import com.razz.eva.domain.ModelEvent
import com.razz.eva.domain.ModelId
import com.razz.eva.domain.ModelWithPrincipalEvent
import com.razz.eva.domain.Pin
import com.razz.eva.domain.Principal
import com.razz.eva.domain.VersionedEvent
import com.razz.eva.domain.Wire
import com.razz.eva.events.EventConsumer
import com.razz.eva.events.EventFormat
import com.razz.eva.events.IntegrationModelEvent
import com.razz.eva.events.UowEvent
import com.razz.eva.serialization.json.JsonFormat
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.time.DurationUnit
import kotlin.time.toDuration
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.*
import java.util.concurrent.Executor

class InMemoryEventBusSpec : FunSpec({

    test("Not started event bus does not accept events") {
        val notStarted = InMemoryEventBus(listOf(consumer()))
        shouldThrow<IllegalStateException> { notStarted.publish(uowEvent()) }
    }

    test("Started and closed event bus does not accept events") {
        val startedAndClosed = InMemoryEventBus(listOf(consumer())).apply {
            start()
            close()
        }
        shouldThrow<IllegalStateException> { startedAndClosed.publish(uowEvent()) }
    }

    test("Event bus distributes event to consumer") {
        val uowEvent = uowEvent()
        val (modelEventId, modelEvent) = uowEvent.modelEvents.first()
        val (chan, consumer) = consumer(modelEvent) { event ->
            matchConsumed(event, modelEvent, modelEventId, uowEvent, buildJsonObject { })
        }
        val bus = InMemoryEventBus(
            consumers = listOf(consumer),
            context = Executor(Runnable::run).asCoroutineDispatcher(),
        ).apply {
            start()
        }
        bus.publish(uowEvent)
        validateResult(chan)
    }

    test("Event bus distributes event to all interested consumers") {
        val uowEvent = uowEvent()
        val (modelEventId, modelEvent) = uowEvent.modelEvents.first()
        val (chan0, consumer0) = consumer(modelEvent) { event ->
            matchConsumed(event, modelEvent, modelEventId, uowEvent, buildJsonObject { })
        }
        val (chan1, consumer1) = consumer(modelEvent) { event ->
            matchConsumed(event, modelEvent, modelEventId, uowEvent, buildJsonObject { })
        }
        val bus = InMemoryEventBus(
            consumers = listOf(consumer0, consumer1),
            context = Executor(Runnable::run).asCoroutineDispatcher(),
        ).apply {
            start()
        }
        bus.publish(uowEvent)
        validateResult(chan0)
        validateResult(chan1)
    }

    test("Event bus distributes different events to dedicated consumers") {
        val uowEvent = uowEvent(TestModelEvent0, TestModelEvent1, TestModelEvent2)
        val (modelEventId0, modelEvent0) = uowEvent.modelEvents[0]
        val (modelEventId1, modelEvent1) = uowEvent.modelEvents[1]
        val (modelEventId2, modelEvent2) = uowEvent.modelEvents[2]
        val (chan0, consumer0) = consumer(modelEvent0) { event ->
            matchConsumed(event, modelEvent0, modelEventId0, uowEvent, buildJsonObject { })
        }
        val (chan1, consumer1) = consumer(modelEvent1) { event ->
            matchConsumed(event, modelEvent1, modelEventId1, uowEvent, buildJsonObject { })
        }
        val (chan2, consumer2) = consumer(modelEvent2) { event ->
            matchConsumed(
                event = event,
                modelEvent = modelEvent2,
                modelEventId = modelEventId2,
                uowEvent = uowEvent,
                payload = buildJsonObject {
                    put("principalId", uowEvent.principal.id.toString())
                    put("principalName", uowEvent.principal.name.toString())
                    put("principalContext",
                        JsonObject(uowEvent.principal.context().mapValues { JsonPrimitive(it.value) }),
                    )
                },
            )
        }
        val bus = InMemoryEventBus(
            consumers = listOf(consumer0, consumer1, consumer2),
            context = Executor(Runnable::run).asCoroutineDispatcher(),
        ).apply {
            start()
        }
        bus.publish(uowEvent)
        validateResult(chan0)
        validateResult(chan1)
        validateResult(chan2)
    }

    test("A consumer reads a versioned event as its class") {
        val rung = BellRung(BellId(UUID.randomUUID()), times = 3)
        val (chan, consumer) = consumer(rung) { event ->
            event.read<BellRung>(bellFormat) shouldBe rung
        }
        val bus = InMemoryEventBus(
            consumers = listOf(consumer),
            context = Executor(Runnable::run).asCoroutineDispatcher(),
        ).apply {
            start()
        }
        bus.publish(uowEvent(rung))
        validateResult(chan)
    }
})

private val bellFormat = EventFormat(JsonFormat.json.serializersModule)

@JvmInline
@Serializable
private value class BellId(override val id: @Contextual UUID) : ModelId<UUID>

@Wire("Bell", Pin("0772dec6"))
private data class BellRung(override val modelId: BellId, val times: Int = 1) : VersionedEvent<BellId> {
    override val modelName: String get() = "Bell"
}

private fun matchConsumed(
    event: IntegrationModelEvent,
    modelEvent: ModelEvent<*>,
    modelEventId: UowEvent.ModelEventId,
    uowEvent: UowEvent,
    payload: JsonObject,
) {
    event.eventName.toString() shouldBe modelEvent.eventName()
    event.id.toUUID() shouldBe modelEventId.uuidValue()
    event.modelId.stringValue() shouldBe modelEvent.modelId.stringValue()
    event.occurredAt shouldBe uowEvent.occurredAt
    event.modelName.toString() shouldBe modelEvent.modelName
    event.uowId.toUUID() shouldBe uowEvent.id.uuidValue()
    event.payload shouldBe payload
}

sealed interface Result {
    object Ok : Result
    data class Error(val e: Throwable) : Result
}

private object TestPrincipal : Principal<UUID> {
    override val id = Principal.Id(UUID.randomUUID())
    override val name = Principal.Name("TestPrincipal")
}

private object TestModelId0 : ModelId<String> {
    override val id = "TestModelId0"
}

private object TestModelId1 : ModelId<String> {
    override val id = "TestModelId0"
}

private object TestModelEvent0 : ModelEvent<TestModelId0> {
    override val modelId = TestModelId0
    override val modelName = "TestModel0"
}

private object TestModelEvent1 : ModelEvent<TestModelId1> {
    override val modelId = TestModelId1
    override val modelName = "TestModel1"
}

private object TestModelEvent2 : ModelWithPrincipalEvent<TestModelId1> {
    override val modelId = TestModelId1
    override val modelName = "TestModel1"
}

private fun uowEvent(vararg modelEvents: ModelEvent<*> = arrayOf(TestModelEvent0)) = UowEvent(
    id = UowEvent.Id.random(),
    uowName = UowEvent.UowName("Fake"),
    principal = TestPrincipal,
    modelEvents = modelEvents.map { UowEvent.ModelEventId.random() to it },
    idempotencyKey = IdempotencyKey.random(),
    params = buildJsonObject {
        put("id", "some-id")
    }.toString(),
    occurredAt = Instant.now(),
    eventFormat = bellFormat,
)

private suspend fun validateResult(chan: Channel<Result>) {
    when (val res = withTimeout(5.toDuration(DurationUnit.SECONDS)) {
        chan.receive()
    }) {
        is Result.Error -> throw res.e
        Result.Ok -> {}
    }
}

private fun consumer(
    modelEvent: ModelEvent<*>,
    matcher: suspend (IntegrationModelEvent) -> Unit,
): Pair<Channel<Result>, EventConsumer> {
    val chan = Channel<Result>(capacity = 100) { }
    return chan to object : EventConsumer {
        override val modelName = IntegrationModelEvent.ModelName(modelEvent.modelName)
        override val eventNames = setOf(IntegrationModelEvent.EventName(modelEvent.eventName()))
        override suspend fun consume(event: IntegrationModelEvent) {
            try {
                matcher(event)
                chan.send(Result.Ok)
            } catch (ex: Throwable) {
                chan.send(Result.Error(ex))
            }
        }
    }
}

private fun consumer() = consumer(TestModelEvent0) { }.second
