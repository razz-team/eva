package com.razz.eva.uow.guarded

import com.razz.eva.domain.Principal
import com.razz.eva.uow.ExecutionContext
import com.razz.eva.uow.InstantiationContext
import com.razz.eva.uow.Retry
import com.razz.eva.uow.UnitOfWorkExecutor
import com.razz.eva.uow.UowParams

/** A chain with no step yet. It has only [then], so a chain always starts with a unit that runs. */
class Composing<P : Principal<*>> internal constructor(
    private val executor: UnitOfWorkExecutor,
    private val principal: P,
    private val retry: Retry?,
    private val name: String?,
    private val allOrNothing: Boolean,
) {

    /**
     * The same chain, written all or nothing. By default a failed write that one unit owns goes to that unit's
     * `onFailure`, and the chain runs again without the unit, so `compose(...).then(a).then(b)` fails as
     * `execute(a); execute(b)` would. All or nothing, the chain asks no unit's `onFailure`, a one-unit chain's
     * included: every failure its retry does not take is rethrown, and a [ChainFailed] given to `execute` is told.
     */
    fun allOrNothing(): Composing<P> = Composing(executor, principal, retry, name, allOrNothing = true)

    /**
     * Adds the unit [uowFactory] builds as the first step. [params] runs in each attempt, after the unit is built,
     * under the primary-read flag. Wrap proofs in it with `proven(...)`: the step's context carries the attempt, and
     * only this unit reads them.
     */
    fun <PARAMS, RESULT, UOW> then(
        uowFactory: (ExecutionContext) -> UOW,
        params: suspend InstantiationContext.() -> PARAMS,
    ): Composed<P, RESULT>
        where PARAMS : UowParams<PARAMS>, RESULT : Any, UOW : GuardedUnitOfWork<P, *, PARAMS, RESULT> =
        Composed(
            executor, principal, retry, name, allOrNothing, listOf(ChainStep.One(ChainUnit(uowFactory) { params() })),
        )
}
