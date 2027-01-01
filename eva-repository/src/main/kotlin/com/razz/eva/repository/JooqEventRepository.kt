package com.razz.eva.repository

import com.razz.eva.domain.ModelId
import com.razz.eva.events.IntegrationModelEvent
import com.razz.eva.events.UowEvent
import com.razz.eva.events.db.tables.ModelEvents.MODEL_EVENTS
import com.razz.eva.events.db.tables.UowEvents.UOW_EVENTS
import com.razz.eva.events.db.tables.records.ModelEventsRecord
import com.razz.eva.events.db.tables.records.UowEventsRecord
import com.razz.eva.persistence.PersistenceException
import com.razz.eva.persistence.PersistenceException.UniqueUowEventRecordViolationException
import com.razz.eva.persistence.executor.QueryExecutor
import com.razz.eva.repository.Fake.FakeId
import com.razz.eva.serialization.json.JsonFormat.json
import com.razz.eva.tracing.contextMap
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import org.jooq.DSLContext
import org.jooq.InsertQuery
import org.jooq.Record

class JooqEventRepository(
    private val queryExecutor: QueryExecutor,
    private val dslContext: DSLContext,
    private val openTelemetry: OpenTelemetry = OpenTelemetry.noop(),
    private val maxEventPayloadSize: Int = 1024 * 1024,
    private val maxParamsSize: Int = 1024 * 1024,
) : EventRepository {

    override suspend fun warmup() {
        toUERecord(Fake.uowEvent)
        toMERecord(FakeId, Fake.uowEvent.integrationEvents.single())
        val select = dslContext.selectFrom(MODEL_EVENTS)
            .limit(1)
        queryExecutor.executeSelect(
            dslContext = dslContext,
            jooqQuery = select,
            table = select.asTable(),
        )
    }

    private fun toMERecord(modelId: ModelId<*>, event: IntegrationModelEvent): ModelEventsRecord {
        val payloadString = event.payload.toString()
        val payloadSize = payloadString.utf8SizeInBytes()

        if (payloadSize > maxEventPayloadSize) {
            throw PersistenceException.EventPayloadTooLargeException(
                modelId = modelId,
                modelEventId = event.id.toUUID(),
                eventId = event.uowId.toUUID(),
                payloadSize = payloadSize,
                maxEventPayloadSize = maxEventPayloadSize,
            )
        }

        return ModelEventsRecord().apply {
            id = event.id.toUUID()
            uowId = event.uowId.toUUID()
            this.modelId = event.modelId.stringValue()
            name = event.eventName.toString()
            modelName = event.modelName.toString()
            occurredAt = event.occurredAt
            payload = payloadString
            event.version?.let { eventVersion = it.toString() }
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
        try {
            insert(
                dslContext.insertQuery(UOW_EVENTS).apply {
                    setRecord(toUERecord(uowEvent))
                },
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

        val modelEventRs = uowEvent.modelEvents.zip(uowEvent.integrationEvents) { (_, modelEvent), event ->
            toMERecord(modelEvent.modelId, event).also {
                val tracingContext = contextMap(openTelemetry.propagators.textMapPropagator)
                if (tracingContext.isNotEmpty()) {
                    it.tracingContext = json.encodeToString(tracingContext)
                }
            }
        }
        if (modelEventRs.isNotEmpty()) {
            insert(
                dslContext.insertQuery(MODEL_EVENTS).apply {
                    for (mer in modelEventRs) {
                        addRecord(mer)
                    }
                },
            )
        }
    }

    private suspend fun <R : Record> insert(query: InsertQuery<R>) {
        queryExecutor.executeQuery(
            dslContext = dslContext,
            jooqQuery = query,
        )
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
}
