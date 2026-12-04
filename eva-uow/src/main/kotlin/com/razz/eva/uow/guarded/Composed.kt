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
    // no unit's onFailure answers a failure: see Composing.allOrNothing
    internal val allOrNothing: Boolean,
    internal val steps: List<ChainStep<P>>,
) {

    // A chain of one then: it runs as execute runs its unit
    internal val isOneUnit: Boolean = steps.size == 1

    /**
     * Adds the unit [uowFactory] builds as the next step, as [Composing.then] adds the first. [params] gets the results
     * of the steps before, nested as [R] is: in each attempt, the results their blocks returned, not yet written, and
     * for a unit whose row was already stored, the result its `onFailure` returned. Use them for values such as ids;
     * a model in them that has unsaved changes cannot be wrapped with `proven(...)`.
     */
    @Suppress("UNCHECKED_CAST")
    fun <PARAMS, RESULT, UOW> then(
        uowFactory: (ExecutionContext) -> UOW,
        params: suspend InstantiationContext.(R) -> PARAMS,
    ): Composed<P, Pair<R, RESULT>>
        where PARAMS : UowParams<PARAMS>, RESULT : Any, UOW : GuardedUnitOfWork<P, *, PARAMS, RESULT> =
        Composed(
            executor, principal, retry, name, allOrNothing,
            steps + ChainStep.One(ChainUnit(uowFactory) { params(it as R) }),
        )

    /**
     * Adds one step that runs the unit [uowFactory] builds once for each item [items] lists. [items] gets the results
     * of the steps before, as [then]'s params lambda does, and runs in each attempt, under the primary-read flag, after
     * the earlier steps' blocks, so a retry lists again. List the items in a stable order, for example sorted by id:
     * the rows of keyed units take the unique index's locks in that order, and two chains that take them in different
     * orders can deadlock. No item runs no unit, and the step's result is an empty list.
     */
    @Suppress("UNCHECKED_CAST")
    fun <ITEM, PARAMS, RESULT, UOW> thenEach(
        items: suspend (R) -> List<ITEM>,
        uowFactory: (ExecutionContext) -> UOW,
        params: suspend InstantiationContext.(ITEM) -> PARAMS,
    ): Composed<P, Pair<R, List<RESULT>>>
        where PARAMS : UowParams<PARAMS>, RESULT : Any, UOW : GuardedUnitOfWork<P, *, PARAMS, RESULT> =
        Composed(
            executor, principal, retry, name, allOrNothing,
            steps + ChainStep.Each({ items(it as R) }, uowFactory, params),
        )

    /**
     * Runs the chain and returns the steps' results, roundtripped over the written models. A retry runs every step
     * again: every unit is built again, and every lambda runs again. When no retry is left, a failure that one unit
     * owns goes to that unit's `onFailure`: a unique violation of its row, or of a model only its row holds events for,
     * and any failure of a chain of one `then`. Its answer becomes its result, and the chain runs again without it, in
     * an attempt that takes no retry. A failure no unit owns is rethrown, and so is every failure of a chain started
     * with [Composing.allOrNothing]. A unit is found again by its name and idempotency key, or by its place for a
     * `then` step: a `thenEach` item without a key that owns a failure has no such identity, so its failure is
     * rethrown. Every keyed unit whose row is stored already costs one attempt, so a keyed `thenEach` over many items
     * is a poor fit. Every unit's block in one attempt reads one instant from its `clock`, so the units decide on one
     * `now`; the next attempt reads a new one.
     */
    suspend fun execute(): R = executor.execute(this, failed = null)

    /**
     * Runs the chain as [execute] does, and before it rethrows a failure, tells [failed] which units the failing
     * attempt ran ([ChainFailed]). It throws what [execute] throws, the same instance.
     */
    suspend fun execute(failed: ChainFailed): R = executor.execute(this, failed)

    // The steps' results nested left to right in pairs, a thenEach step's as the list of its units' results.
    @Suppress("UNCHECKED_CAST")
    internal fun results(perStep: List<List<Any?>>): R = nested(perStep) as R

    // The results of the first steps, as many as [perStep] holds, nested as the params lambda of the next step gets
    // them; null before the first step.
    internal fun nested(perStep: List<List<Any?>>): Any? {
        val results = steps.zip(perStep) { step, units -> step.result(units) }
        return results.drop(1).fold(results.firstOrNull()) { earlier: Any?, next -> earlier to next }
    }
}
