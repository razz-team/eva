package com.razz.eva.uow.guarded

import com.razz.eva.IdempotencyKey
import com.razz.eva.domain.ModelEvent
import com.razz.eva.domain.ModelId
import com.razz.eva.domain.Principal
import com.razz.eva.events.UowEvent
import com.razz.eva.persistence.PersistenceException
import com.razz.eva.persistence.PrimaryConnectionRequiredFlag
import com.razz.eva.uow.Changes
import com.razz.eva.uow.ExecutionContext
import com.razz.eva.uow.InstantiationContext
import com.razz.eva.uow.PersistedRow
import com.razz.eva.uow.UowParams
import kotlinx.coroutines.withContext

/** One step of a chain: one unit ([then]), or one unit per item ([thenEach]). */
internal sealed interface ChainStep<P : Principal<*>> {

    /** The units this step runs in this attempt, given the results of the steps before it ([earlier]). */
    suspend fun units(earlier: Any?): List<ChainUnit<P, *, *, *>>

    /** The step's result, from the results of the units [units] listed, in order. */
    fun result(results: List<Any?>): Any?

    class One<P : Principal<*>>(private val unit: ChainUnit<P, *, *, *>) : ChainStep<P> {
        override suspend fun units(earlier: Any?): List<ChainUnit<P, *, *, *>> = listOf(unit)
        override fun result(results: List<Any?>): Any? = results.single()
    }

    class Each<P, ITEM, PARAMS, RESULT, UOW>(
        private val items: suspend (Any?) -> List<ITEM>,
        private val uowFactory: (ExecutionContext) -> UOW,
        private val params: suspend InstantiationContext.(ITEM) -> PARAMS,
    ) : ChainStep<P>
        where P : Principal<*>,
              PARAMS : UowParams<PARAMS>,
              RESULT : Any,
              UOW : GuardedUnitOfWork<P, *, PARAMS, RESULT> {
        override suspend fun units(earlier: Any?): List<ChainUnit<P, *, *, *>> =
            withContext(PrimaryConnectionRequiredFlag) {
                items(earlier)
            }.map { item -> ChainUnit(uowFactory) { params(item) } }
        override fun result(results: List<Any?>): Any? = results
    }
}

/** One unit of a chain step, with the params lambda that builds its params in each attempt. */
internal class ChainUnit<P, PARAMS, RESULT, UOW>(
    private val uowFactory: (ExecutionContext) -> UOW,
    private val params: suspend InstantiationContext.(Any?) -> PARAMS,
) where P : Principal<*>, PARAMS : UowParams<PARAMS>, RESULT : Any, UOW : GuardedUnitOfWork<P, *, PARAMS, RESULT> {

    /**
     * Builds the unit with [context], has [admit] check it, and builds its params under the primary-read flag, given
     * the results of the steps before it ([earlier]).
     */
    suspend fun prepare(
        context: ExecutionContext,
        attempt: InstantiationContext,
        earlier: Any?,
        admit: (GuardedUnitOfWork<P, *, *, *>) -> Unit,
    ): Prepared<P> {
        val uow = uowFactory(context)
        admit(uow)
        val built = withContext(PrimaryConnectionRequiredFlag) { attempt.params(earlier) }
        return Prepared(
            uow = uow,
            idempotencyKey = built.idempotencyKey,
            perform = { principal -> uow.tryPerform(principal, built) },
            failed = { ex -> uow.onFailure(built, ex) },
            row = { id, events -> PersistedRow(id, uow.name(), built, events) },
        )
    }
}

/** A unit built for an attempt, with its params: what runs its block, answers its failure, and writes its row. */
internal class Prepared<P : Principal<*>>(
    val uow: GuardedUnitOfWork<P, *, *, *>,
    val idempotencyKey: IdempotencyKey?,
    private val perform: suspend (P) -> Changes<*>,
    private val failed: suspend (PersistenceException) -> Any,
    private val row: (UowEvent.Id, List<ModelEvent<out ModelId<out Comparable<*>>>>) -> PersistedRow<*>,
) {
    suspend fun perform(principal: P): Changes<*> = perform.invoke(principal)

    /** The unit's own `onFailure`, with the params and the reads of the attempt that built it. */
    suspend fun failed(ex: PersistenceException): Any = failed.invoke(ex)

    fun row(id: UowEvent.Id, events: List<ModelEvent<out ModelId<out Comparable<*>>>>): PersistedRow<*> =
        row.invoke(id, events)
}

/** What a unit of an attempt left for the chain's result: the unit as it ran, or the result kept for a dropped one. */
internal sealed interface ChainSlot {
    val result: Any?
}

/**
 * A unit an attempt ran: the unit and its params, the id of its row, the changes its block returned, and how a later
 * attempt finds it again if it is dropped ([identity], null for a unit no later attempt can tell apart).
 */
internal class Ran<P : Principal<*>>(
    val prepared: Prepared<P>,
    val rowId: UowEvent.Id,
    val changes: Changes<*>,
    val identity: SkipIdentity?,
) : ChainSlot {
    val uow: GuardedUnitOfWork<P, *, *, *> = prepared.uow
    override val result: Any? = changes.result
}

/** A unit an earlier attempt dropped, and the result its `onFailure` returned. */
internal class Kept(override val result: Any) : ChainSlot
