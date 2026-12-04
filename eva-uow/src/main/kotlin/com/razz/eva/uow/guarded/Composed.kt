package com.razz.eva.uow.guarded

import com.razz.eva.domain.Principal
import com.razz.eva.uow.ExecutionContext
import com.razz.eva.uow.InstantiationContext
import com.razz.eva.uow.Retry
import com.razz.eva.uow.UnitOfWorkExecutor
import com.razz.eva.uow.UowParams

/**
 * A chain of one step or more, run by [UnitOfWorkExecutor.compose]: guarded units of work under one principal, written
 * in one transaction, with a `uow_events` row for each unit under its own name, params and idempotency key, holding
 * the events its block raised. Each unit's block starts from the changes of the unit before it, and a guarded model one
 * unit changed is locked for every later unit ([ChainOverlapException]). [R] is the results of its steps, nested left
 * to right in pairs: two steps destructure as `val (a, b) = ...`, three as `val (ab, c) = ...`.
 */
class Composed<P : Principal<*>, R> internal constructor(
    private val executor: UnitOfWorkExecutor,
    internal val principal: P,
    internal val retry: Retry?,
    internal val name: String?,
    internal val steps: List<ChainStep<P>>,
) {

    // A chain of one then: it runs as execute runs its unit
    internal val isOneUnit: Boolean = steps.size == 1

    /** Adds the unit [uowFactory] builds as the next step, as [Composing.then] adds the first. */
    fun <PARAMS, RESULT, UOW> then(
        uowFactory: (ExecutionContext) -> UOW,
        params: suspend InstantiationContext.() -> PARAMS,
    ): Composed<P, Pair<R, RESULT>>
        where PARAMS : UowParams<PARAMS>, RESULT : Any, UOW : GuardedUnitOfWork<P, *, PARAMS, RESULT> =
        Composed(executor, principal, retry, name, steps + ChainStep.One(ChainUnit(uowFactory, params)))

    /**
     * Adds one step that runs the unit [uowFactory] builds once for each item [items] lists. [items] runs in each
     * attempt, under the primary-read flag, after the earlier steps' blocks, so a retry lists again. No item runs no
     * unit, and the step's result is an empty list.
     */
    fun <ITEM, PARAMS, RESULT, UOW> thenEach(
        items: suspend () -> List<ITEM>,
        uowFactory: (ExecutionContext) -> UOW,
        params: suspend InstantiationContext.(ITEM) -> PARAMS,
    ): Composed<P, Pair<R, List<RESULT>>>
        where PARAMS : UowParams<PARAMS>, RESULT : Any, UOW : GuardedUnitOfWork<P, *, PARAMS, RESULT> =
        Composed(executor, principal, retry, name, steps + ChainStep.Each(items, uowFactory, params))

    /**
     * Runs the chain and returns the steps' results, roundtripped over the written models. A retry runs every step
     * again: every unit is built again, and every lambda runs again. When no retry is left, the chain rethrows.
     */
    suspend fun execute(): R = executor.execute(this)

    // The steps' results nested left to right in pairs, a thenEach step's as the list of its units' results.
    @Suppress("UNCHECKED_CAST")
    internal fun results(perStep: List<List<Any?>>): R {
        val results = steps.zip(perStep) { step, units -> step.result(units) }
        return results.drop(1).fold(results.first()) { earlier: Any?, next -> earlier to next } as R
    }
}
