package com.razz.eva.uow

import com.razz.eva.IdempotencyKey
import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelEvent
import com.razz.eva.domain.ModelId
import com.razz.eva.domain.Principal
import com.razz.eva.events.EventFormat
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
import com.razz.eva.uow.PersistingAccumulator.Factory.newPersistingAccumulator
import com.razz.eva.uow.PersistingMode.PARALLEL_OUT_OF_ORDER
import com.razz.eva.uow.PersistingMode.SEQUENTIAL_FIFO
import com.razz.eva.events.UowEvent.ModelEventId
import com.razz.eva.events.UowEvent.UowName
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.time.Instant

class Persisting(
    private val transactionManager: TransactionManager<*>,
    private val modelRepos: ModelRepos,
    private val entityRepos: EntityRepos,
    private val eventRepository: EventRepository,
    private val eventPublisher: EventPublisher = NoopEventPublisher,
    private val paramsSerializer: ParamsSerializer,
    private val eventFormat: EventFormat? = null,
) {

    init {
        val events = modelRepos.eventTypes()
        if (eventFormat == null) EventFormat.checkNoneIsVersioned(events) else eventFormat.check(events)
    }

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
        inTransaction(now, persistOrder, connectionMode) { persisting, startedAt ->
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
                    eventFormat = eventFormat,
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
        persistOrder: PersistOrder,
        connectionMode: ConnectionMode,
        block: (PersistingAccumulator, Instant) -> List<UowEvent>,
    ): Pair<List<UowEvent>, List<Model<*, *>>> {
        val persistingMode = when (persistOrder) {
            PersistOrder.Registration -> SEQUENTIAL_FIFO
            is PersistOrder.Custom -> SEQUENTIAL_FIFO
            PersistOrder.Unspecified -> if (transactionManager.supportsPipelining()) {
                PARALLEL_OUT_OF_ORDER
            } else {
                SEQUENTIAL_FIFO
            }
        }
        val persisting = newPersistingAccumulator(persistOrder, modelRepos, entityRepos)
        val uowEvents = block(persisting, now)
        val flushed = transactionManager.inTransaction(connectionMode) { _ ->
            flush(persisting, uowEvents, transactionalContext(now), persistingMode)
        }
        return uowEvents to flushed
    }

    private suspend fun flush(
        accumulator: PersistingAccumulator,
        uowEvents: List<UowEvent>,
        context: TransactionalContext,
        mode: PersistingMode,
    ): List<Model<*, *>> = when (mode) {
        PARALLEL_OUT_OF_ORDER -> coroutineScope {
            val flushed = accumulator.accumulated().map { operation ->
                async { operation(context) }
            }
            // one coroutine for all the rows, so they are inserted in their order
            launch { uowEvents.forEach { eventRepository.add(it) } }
            flushed.awaitAll().flatten()
        }
        SEQUENTIAL_FIFO -> {
            val flushed = accumulator.accumulated().map { operation ->
                operation(context)
            }
            uowEvents.forEach { eventRepository.add(it) }
            flushed.flatten()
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
