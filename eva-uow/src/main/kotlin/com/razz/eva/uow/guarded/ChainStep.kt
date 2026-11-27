package com.razz.eva.uow.guarded

import com.razz.eva.domain.Principal
import com.razz.eva.persistence.PrimaryConnectionRequiredFlag
import com.razz.eva.uow.Changes
import com.razz.eva.uow.ExecutionContext
import com.razz.eva.uow.InstantiationContext
import com.razz.eva.uow.PersistedStep
import com.razz.eva.uow.UowParams
import kotlinx.coroutines.withContext

/** One step of a chain: one unit ([then]), or one unit per item ([thenEach]). */
internal sealed interface ChainStep<P : Principal<*>> {

    /** The units this step runs in this attempt. */
    suspend fun units(): List<ChainUnit<P, *, *, *>>

    /** The step's result, from the results of the units [units] listed, in order. */
    fun result(results: List<Any?>): Any?

    class One<P : Principal<*>>(private val unit: ChainUnit<P, *, *, *>) : ChainStep<P> {
        override suspend fun units(): List<ChainUnit<P, *, *, *>> = listOf(unit)
        override fun result(results: List<Any?>): Any? = results.single()
    }

    class Each<P, ITEM, PARAMS, RESULT, UOW>(
        private val items: suspend () -> List<ITEM>,
        private val uowFactory: (ExecutionContext) -> UOW,
        private val params: suspend InstantiationContext.(ITEM) -> PARAMS,
    ) : ChainStep<P>
        where P : Principal<*>,
              PARAMS : UowParams<PARAMS>,
              RESULT : Any,
              UOW : GuardedUnitOfWork<P, *, PARAMS, RESULT> {
        override suspend fun units(): List<ChainUnit<P, *, *, *>> = withContext(PrimaryConnectionRequiredFlag) {
            items()
        }.map { item -> ChainUnit(uowFactory) { params(item) } }
        override fun result(results: List<Any?>): Any? = results
    }
}

/** One unit of a chain step, with the params lambda that builds its params in each attempt. */
internal class ChainUnit<P, PARAMS, RESULT, UOW>(
    private val uowFactory: (ExecutionContext) -> UOW,
    private val params: suspend InstantiationContext.() -> PARAMS,
) where P : Principal<*>, PARAMS : UowParams<PARAMS>, RESULT : Any, UOW : GuardedUnitOfWork<P, *, PARAMS, RESULT> {

    /**
     * Builds the unit with [context], has [admit] check it, builds its params under the primary-read flag, and runs
     * its block with [perform] around it.
     */
    suspend fun run(
        context: ExecutionContext,
        attempt: InstantiationContext,
        principal: P,
        admit: (GuardedUnitOfWork<P, *, *, *>) -> Unit,
        perform: suspend (String, suspend () -> Changes<*>) -> Changes<*>,
    ): Ran<P> {
        val uow = uowFactory(context)
        admit(uow)
        val built = withContext(PrimaryConnectionRequiredFlag) { attempt.params() }
        check(built.idempotencyKey == null) {
            "${uow.name().ifEmpty { "A guarded unit of work" }} carries an idempotency key, and a chain writes one " +
                "row for all its units: run it with execute, or drop the key"
        }
        val changes = perform(uow.name()) { uow.tryPerform(principal, built) }
        return Ran(uow, PersistedStep(uow.name(), built), changes)
    }

    /** A unit an attempt ran: the unit, its params for the audit row, and the changes its block returned. */
    class Ran<P : Principal<*>>(
        val uow: GuardedUnitOfWork<P, *, *, *>,
        val step: PersistedStep<*>,
        val changes: Changes<*>,
    )
}
