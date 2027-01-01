package com.razz.eva.events

import com.razz.eva.IdempotencyKey
import com.razz.eva.domain.ModelEvent
import com.razz.eva.domain.ModelWithPrincipalEvent
import com.razz.eva.domain.Principal
import com.razz.eva.domain.VersionedEvent
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.util.*
import java.util.UUID.randomUUID

data class UowEvent(
    val id: Id,
    val uowName: UowName,
    val principal: Principal<*>,
    val modelEvents: List<Pair<ModelEventId, ModelEvent<*>>>,
    val idempotencyKey: IdempotencyKey?,
    val params: String,
    val occurredAt: Instant,
    private val eventFormat: EventFormat? = null,
) {

    /** The model events as they are published. The outbox and every publisher take them from here. */
    val integrationEvents: List<IntegrationModelEvent> by lazy {
        modelEvents.map { (eventId, event) ->
            val (own, version) = written(event)
            val principalPart = if (event is ModelWithPrincipalEvent) PrincipalPart(principal).json() else mapOf()
            IntegrationModelEvent(
                id = IntegrationModelEvent.EventId(eventId.uuidValue()),
                eventName = IntegrationModelEvent.EventName(event.eventName()),
                uowId = IntegrationModelEvent.UowId(id.uuidValue()),
                modelId = IntegrationModelEvent.ModelId(event.modelId.stringValue()),
                modelName = IntegrationModelEvent.ModelName(event.modelName),
                occurredAt = occurredAt,
                payload = JsonObject(principalPart + own),
                version = version,
            )
        }
    }

    private fun written(event: ModelEvent<*>): Pair<JsonObject, EventVersion?> {
        if (event is VersionedEvent<*>) {
            return checkNotNull(eventFormat) {
                "${event.eventName()} is a versioned event: Persisting needs the EventFormat of the service"
            }.write(event)
        }
        EventFormat.checkNotVersioned(event)
        return event.integrationEvent() to null
    }

    @JvmInline
    value class Id(private val id: UUID) {
        override fun toString() = id.toString()
        fun uuidValue() = id

        companion object {
            fun random() = Id(randomUUID())
        }
    }

    @JvmInline
    value class ModelEventId(private val id: UUID) {
        override fun toString() = id.toString()
        fun uuidValue() = id

        companion object {
            fun random() = ModelEventId(randomUUID())
        }
    }

    @JvmInline
    value class UowName(private val name: String) {
        override fun toString() = name
        fun stringValue() = name
    }
}
