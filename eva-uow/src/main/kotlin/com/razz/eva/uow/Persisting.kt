package com.razz.eva.uow

import com.razz.eva.IdempotencyKey
import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelEvent
import com.razz.eva.domain.ModelId
import com.razz.eva.domain.Principal
import com.razz.eva.events.EventPublisher
import com.razz.eva.events.UowEvent
import com.razz.eva.persistence.ConnectionMode
import com.razz.eva.persistence.ConnectionMode.REQUIRE_NEW
import com.razz.eva.persistence.TransactionManager
import com.razz.eva.repository.EntityRepos
import com.razz.eva.repository.EventRepository
import com.razz.eva.repository.ModelRepos
import com.razz.eva.repository.TransactionalContext
import com.razz.eva.repository.TransactionalContext.Companion.transactionalContext
import com.razz.eva.repository.sendsAtOnce
import com.razz.eva.events.UowEvent.ModelEventId
import com.razz.eva.events.UowEvent.UowName
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import java.time.Instant

class Persisting(
    private val transactionManager: TransactionManager<*>,
    private val modelRepos: ModelRepos,
    private val entityRepos: EntityRepos,
    private val eventRepository: EventRepository,
    private val eventPublisher: EventPublisher = NoopEventPublisher,
    private val paramsSerializer: ParamsSerializer,
) {

    constructor(
        transactionManager: TransactionManager<*>,
        modelRepos: ModelRepos,
        eventRepository: EventRepository,
        paramsSerializer: ParamsSerializer,
    ) : this(
        transactionManager = transactionManager,
        modelRepos = modelRepos,
        entityRepos = EntityRepos(),
        eventRepository = eventRepository,
        eventPublisher = NoopEventPublisher,
        paramsSerializer = paramsSerializer,
    )

    private object NoopEventPublisher : EventPublisher {
        override suspend fun publish(uowEvent: UowEvent) = Unit
    }

    internal suspend fun <PARAMS : UowParams<PARAMS>> persist(
        uowName: String,
        params: PARAMS,
        principal: Principal<*>,
        modelChanges: List<ModelChange>,
        entityChanges: Collection<EntityChange>,
        now: Instant,
        persistOrder: PersistOrder,
        connectionMode: ConnectionMode,
    ): Pair<UowEvent, List<Model<*, *>>> {
        // taken before the sort: events keep registration order whatever order the rows are written in
        val row = PersistedRow(UowEvent.Id.random(), uowName, params, modelChanges.flatMap(ModelChange::modelEvents))
        val (uowEvents, flushed) = persist(
            rows = listOf(row),
            principal = principal,
            modelChanges = modelChanges,
            entityChanges = entityChanges,
            now = now,
            persistOrder = persistOrder,
            connectionMode = connectionMode,
        )
        return uowEvents.single() to flushed
    }

    /**
     * Persists [modelChanges] and [entityChanges] in one transaction, with one `uow_events` row for each of [rows],
     * inserted in their order after the models. Returns the rows' events in the same order.
     */
    internal suspend fun persist(
        rows: List<PersistedRow<*>>,
        principal: Principal<*>,
        modelChanges: List<ModelChange>,
        entityChanges: Collection<EntityChange>,
        now: Instant,
        persistOrder: PersistOrder,
        connectionMode: ConnectionMode,
    ): Pair<List<UowEvent>, List<Model<*, *>>> =
        inTransaction(now, connectionMode) { persisting, startedAt ->
            modelChanges.inWriteOrder(persistOrder).forEach { change ->
                change.persist(persisting)
            }
            entityChanges.forEach { change ->
                change.persist(persisting)
            }
            rows.map { row ->
                UowEvent(
                    id = row.id,
                    uowName = UowName(row.uowName),
                    principal = principal,
                    modelEvents = row.modelEvents.map { ModelEventId.random() to it },
                    idempotencyKey = row.idempotencyKey,
                    params = row.serialized(paramsSerializer),
                    occurredAt = startedAt,
                )
            }
        }

    internal suspend fun publish(uowEvent: UowEvent) {
        eventPublisher.publish(uowEvent)
    }

    /**
     * Opens the write transaction the executor scopes a whole [WriteTxScope.FULL_UOW] attempt in;
     * [persist] then joins it with [ConnectionMode.REQUIRE_EXISTING].
     */
    internal suspend fun <R> transactionally(block: suspend () -> R): R {
        return transactionManager.inTransaction(REQUIRE_NEW) { _ ->
            block()
        }
    }

    private suspend fun inTransaction(
        now: Instant,
        connectionMode: ConnectionMode,
        block: (PersistingAccumulator, Instant) -> List<UowEvent>,
    ): Pair<List<UowEvent>, List<Model<*, *>>> {
        val pipelining = transactionManager.supportsPipelining()
        val persisting = PersistingAccumulator(modelRepos, entityRepos, pipelining)
        val uowEvents = block(persisting, now)
        val rows = uowEvents.map { uowEvent ->
            FlushWrite(pipelining && eventRepository.sendsAtOnce()) {
                eventRepository.add(uowEvent)
                listOf()
            }
        }
        val flushed = transactionManager.inTransaction(connectionMode) { _ ->
            flush(persisting.writes + rows, transactionalContext(now))
        }
        return uowEvents to flushed
    }

    // Neighbours that are sent at once go together. Any other write runs alone: after every write before it has
    // succeeded, and before any behind it starts.
    private suspend fun flush(writes: List<FlushWrite>, context: TransactionalContext): List<Model<*, *>> {
        val flushed = mutableListOf<Model<*, *>>()
        val together = mutableListOf<FlushWrite>()
        for (write in writes) {
            if (write.sentAtOnce) {
                together += write
            } else {
                flushed += sendTogether(together, context)
                together.clear()
                flushed += write(context)
            }
        }
        return flushed + sendTogether(together, context)
    }

    // UNDISPATCHED: each write runs in this thread up to its first wait, and by then its statement is with the driver.
    // The unit of work gets the first failure in its own order: Postgres refuses what follows a failed statement, so
    // the writes behind it fail as well, with an error that names no cause.
    private suspend fun sendTogether(
        writes: List<FlushWrite>,
        context: TransactionalContext,
    ): List<Model<*, *>> {
        if (writes.isEmpty()) return listOf()
        return supervisorScope {
            val sent = mutableListOf<Deferred<List<Model<*, *>>>>()
            for (write in writes) {
                val answer = async(start = CoroutineStart.UNDISPATCHED) { write(context.asSentTogether()) }
                sent += answer
                // failed before it was sent, so nothing in the database stops the writes behind it
                if (answer.isCancelled) break
            }
            sent.flatMap { it.await() }
        }
    }
}

/**
 * One `uow_events` row: the id it is written under, chosen before the write so a violation of its unique index can be
 * told apart from another row's, the unit of work's name and params, and the model events it carries.
 */
internal class PersistedRow<PARAMS : UowParams<PARAMS>>(
    val id: UowEvent.Id,
    val uowName: String,
    private val params: PARAMS,
    val modelEvents: List<ModelEvent<out ModelId<out Comparable<*>>>>,
) {
    val idempotencyKey: IdempotencyKey? = params.idempotencyKey

    fun serialized(serializer: ParamsSerializer): String = serializer.serialize(params)
}
