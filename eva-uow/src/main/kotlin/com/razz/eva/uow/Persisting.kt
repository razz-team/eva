package com.razz.eva.uow

import com.razz.eva.IdempotencyKey
import com.razz.eva.domain.Model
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
import java.util.UUID.randomUUID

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
    ): Pair<UowEvent, List<Model<*, *>>> = persist(
        uowName = uowName,
        params = { paramsSerializer.serialize(params) },
        idempotencyKey = params.idempotencyKey,
        principal = principal,
        modelChanges = modelChanges,
        entityChanges = entityChanges,
        now = now,
        persistOrder = persistOrder,
        connectionMode = connectionMode,
    )

    /**
     * Persists the changes of a chain under [uowName], with one row whose params list every unit that ran, in run
     * order: `{"steps":[{"uow":<name>,"params":<params>}, ...]}`, each unit's params as the [ParamsSerializer] wrote
     * them.
     */
    internal suspend fun persist(
        uowName: String,
        steps: List<PersistedStep<*>>,
        principal: Principal<*>,
        modelChanges: List<ModelChange>,
        entityChanges: Collection<EntityChange>,
        now: Instant,
        persistOrder: PersistOrder,
        connectionMode: ConnectionMode,
    ): Pair<UowEvent, List<Model<*, *>>> = persist(
        uowName = uowName,
        params = {
            steps.joinToString(separator = ",", prefix = "{\"steps\":[", postfix = "]}") { step ->
                "{\"uow\":${jsonString(step.uowName)},\"params\":${step.serialized(paramsSerializer)}}"
            }
        },
        idempotencyKey = null,
        principal = principal,
        modelChanges = modelChanges,
        entityChanges = entityChanges,
        now = now,
        persistOrder = persistOrder,
        connectionMode = connectionMode,
    )

    private suspend fun persist(
        uowName: String,
        params: () -> String,
        idempotencyKey: IdempotencyKey?,
        principal: Principal<*>,
        modelChanges: List<ModelChange>,
        entityChanges: Collection<EntityChange>,
        now: Instant,
        persistOrder: PersistOrder,
        connectionMode: ConnectionMode,
    ): Pair<UowEvent, List<Model<*, *>>> {
        val (uowEvent, flushed) = inTransaction(now, persistOrder, connectionMode) { persisting, startedAt ->
            // taken before the sort: events keep registration order whatever order the rows are written in
            val events = modelChanges.flatMap(ModelChange::modelEvents)
            modelChanges.inWriteOrder(persistOrder).forEach { change ->
                change.persist(persisting)
            }
            entityChanges.forEach { change ->
                change.persist(persisting)
            }
            UowEvent(
                id = UowEvent.Id(randomUUID()),
                uowName = UowName(uowName),
                principal = principal,
                modelEvents = events.map { ModelEventId.random() to it },
                idempotencyKey = idempotencyKey,
                params = params(),
                occurredAt = startedAt,
            )
        }
        return uowEvent to flushed
    }

    private fun jsonString(value: String): String = buildString {
        append('"')
        for (char in value) {
            when {
                char == '"' -> append("\\\"")
                char == '\\' -> append("\\\\")
                char < ' ' -> append("\\u%04x".format(char.code))
                else -> append(char)
            }
        }
        append('"')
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
        block: (PersistingAccumulator, Instant) -> UowEvent,
    ): Pair<UowEvent, List<Model<*, *>>> {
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
        val uowEvent = block(persisting, now)
        val flushed = transactionManager.inTransaction(connectionMode) { _ ->
            flush(persisting, uowEvent, transactionalContext(now), persistingMode)
        }
        return uowEvent to flushed
    }

    private suspend fun flush(
        accumulator: PersistingAccumulator,
        uowEvent: UowEvent,
        context: TransactionalContext,
        mode: PersistingMode,
    ): List<Model<*, *>> = when (mode) {
        PARALLEL_OUT_OF_ORDER -> coroutineScope {
            val flushed = accumulator.accumulated().map { operation ->
                async { operation(context) }
            }
            launch { eventRepository.add(uowEvent) }
            flushed.awaitAll().flatten()
        }
        SEQUENTIAL_FIFO -> {
            val flushed = accumulator.accumulated().map { operation ->
                operation(context)
            }
            eventRepository.add(uowEvent)
            flushed.flatten()
        }
    }
}

/** One unit a chain ran, for the chain's row: its name and the params it ran with. */
internal class PersistedStep<PARAMS : UowParams<PARAMS>>(
    val uowName: String,
    private val params: PARAMS,
) {
    fun serialized(serializer: ParamsSerializer): String = serializer.serialize(params)
}
