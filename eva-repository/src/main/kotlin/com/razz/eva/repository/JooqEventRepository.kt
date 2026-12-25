package com.razz.eva.repository

import com.razz.eva.domain.ModelEvent
import com.razz.eva.domain.ModelWithPrincipalEvent
import com.razz.eva.domain.Principal
import com.razz.eva.events.UowEvent
import com.razz.eva.events.UowEvent.ModelEventId
import com.razz.eva.events.db.tables.ModelEvents.MODEL_EVENTS
import com.razz.eva.events.db.tables.UowEvents.UOW_EVENTS
import com.razz.eva.events.db.tables.records.ModelEventsRecord
import com.razz.eva.events.db.tables.records.UowEventsRecord
import com.razz.eva.persistence.PersistenceException
import com.razz.eva.persistence.PersistenceException.UniqueUowEventRecordViolationException
import com.razz.eva.persistence.executor.PipeliningQueryExecutor
import com.razz.eva.persistence.executor.QueryExecutor
import com.razz.eva.repository.Fake.FakeModelEvent
import com.razz.eva.serialization.json.JsonFormat.json
import com.razz.eva.tracing.contextMap
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jooq.DSLContext
import org.jooq.Insert
import org.jooq.impl.DSL

class JooqEventRepository(
    private val queryExecutor: QueryExecutor,
    private val dslContext: DSLContext,
    private val openTelemetry: OpenTelemetry = OpenTelemetry.noop(),
    private val maxEventPayloadSize: Int = 1024 * 1024,
    private val maxParamsSize: Int = 1024 * 1024,
) : EventRepository {

    internal val pipelines: Boolean = queryExecutor is PipeliningQueryExecutor

    override suspend fun warmup() {
        toUERecord(Fake.uowEvent)
        toMERecord(
            uowEvent = Fake.uowEvent,
            eventId = FakeModelEvent.eventId,
            modelEvent = FakeModelEvent,
        )
        val select = dslContext.selectFrom(MODEL_EVENTS)
            .limit(1)
        queryExecutor.executeSelect(
            dslContext = dslContext,
            jooqQuery = select,
            table = select.asTable(),
        )
    }

    private fun toMERecord(
        uowEvent: UowEvent,
        eventId: ModelEventId,
        modelEvent: ModelEvent<*>,
    ): ModelEventsRecord {
        val payloadString = modelEvent.payload(uowEvent.principal).toString()
        val payloadSize = payloadString.utf8SizeInBytes()

        if (payloadSize > maxEventPayloadSize) {
            throw PersistenceException.EventPayloadTooLargeException(
                modelId = modelEvent.modelId,
                modelEventId = eventId.uuidValue(),
                eventId = uowEvent.id.uuidValue(),
                payloadSize = payloadSize,
                maxEventPayloadSize = maxEventPayloadSize,
            )
        }

        return ModelEventsRecord().apply {
            id = eventId.uuidValue()
            uowId = uowEvent.id.uuidValue()
            modelId = modelEvent.modelId.stringValue()
            name = modelEvent.eventName()
            modelName = modelEvent.modelName
            occurredAt = uowEvent.occurredAt
            payload = payloadString
        }
    }

    private fun toUERecord(uowEvent: UowEvent): UowEventsRecord {
        return UowEventsRecord().apply {
            id = uowEvent.id.uuidValue()
            name = uowEvent.uowName.toString()
            idempotencyKey = uowEvent.idempotencyKey?.stringValue()
            principalId = uowEvent.principal.id.toString()
            principalName = uowEvent.principal.name.toString()
            occurredAt = uowEvent.occurredAt
            modelEvents = uowEvent.modelEvents
                .map { (id, _) -> id.uuidValue() }
                .toTypedArray()
            params = boundedParams(uowEvent)
        }
    }

    private fun boundedParams(uowEvent: UowEvent): String {
        val paramsSize = uowEvent.params.utf8SizeInBytes()
        return if (paramsSize > maxParamsSize) {
            // params is an audit aid: unlike a model event payload, an oversized value must not
            // fail the unit of work, so the audit row keeps a self-describing marker instead
            Span.current().addEvent(
                "uow_events.params elided",
                Attributes.of(
                    AttributeKey.stringKey("uow.name"), uowEvent.uowName.toString(),
                    AttributeKey.longKey("params.bytes"), paramsSize.toLong(),
                    AttributeKey.longKey("params.max"), maxParamsSize.toLong(),
                ),
            )
            """{"_params_elided":{"bytes":$paramsSize,"max":$maxParamsSize}}"""
        } else {
            uowEvent.params
        }
    }

    override suspend fun add(uowEvent: UowEvent) {
        val uowEventR = toUERecord(uowEvent)
        val modelEventRs = uowEvent.modelEvents.map { (id, event) ->
            toMERecord(
                uowEvent = uowEvent,
                eventId = id,
                modelEvent = event,
            ).also {
                val tracingContext = contextMap(openTelemetry.propagators.textMapPropagator)
                if (tracingContext.isNotEmpty()) {
                    it.tracingContext = json.encodeToString(tracingContext)
                }
            }
        }
        try {
            queryExecutor.executeQuery(
                dslContext = dslContext,
                jooqQuery = insertOf(uowEventR, modelEventRs),
            )
        } catch (ex: Exception) {
            val uniqueConstraintName = queryExecutor.extractUniqueConstraintName(ex, UOW_EVENTS) ?: throw ex
            throw UniqueUowEventRecordViolationException(
                uowId = uowEvent.id.uuidValue(),
                uowName = uowEvent.uowName.stringValue(),
                idempotencyKey = uowEvent.idempotencyKey,
                constraintName = uniqueConstraintName.name,
            )
        }
    }

    // One statement, so one round trip. The main insert is the uow_events one, which Postgres 14 to 18 run before the
    // one in the WITH clause, so inserted_at of a unit of work is never later than that of its model events. Postgres
    // documents no order for the two, so a spec checks it.
    private fun insertOf(
        uowEventR: UowEventsRecord,
        modelEventRs: List<ModelEventsRecord>,
    ): Insert<UowEventsRecord> {
        if (modelEventRs.isEmpty()) return dslContext.insertInto(UOW_EVENTS).set(uowEventR)
        val modelEvents = modelEventRs.drop(1)
            .fold(dslContext.insertInto(MODEL_EVENTS).set(modelEventRs.first())) { insert, modelEventR ->
                insert.newRecord().set(modelEventR)
            }
            .returning(MODEL_EVENTS.ID)
        return dslContext.with(MODEL_EVENTS_CTE).`as`(modelEvents).insertInto(UOW_EVENTS).set(uowEventR)
    }

    private fun ModelEvent<*>.payload(principal: Principal<*>): JsonObject {
        return when (this) {
            is ModelWithPrincipalEvent -> {
                val principalPayload = buildJsonObject {
                    put("principalId", principal.id.toString())
                    put("principalName", principal.name.toString())
                    put("principalContext", JsonObject(principal.context().mapValues { JsonPrimitive(it.value) }))
                }
                return JsonObject(principalPayload + integrationEvent())
            }
            else -> {
                integrationEvent()
            }
        }
    }

    private fun String.utf8SizeInBytes(): Int {
        var totalBytes = 0
        val charIterator = this.iterator()
        for (character in charIterator) {
            when {
                character <= '\u007F' -> totalBytes += 1
                character <= '\u07FF' -> totalBytes += 2
                Character.isHighSurrogate(character) -> {
                    totalBytes += 4
                    if (charIterator.hasNext()) {
                        val _ = charIterator.next()
                    }
                }
                else -> totalBytes += 3
            }
        }
        return totalBytes
    }

    private companion object {
        private val MODEL_EVENTS_CTE = DSL.name("inserted_model_events")
    }
}
