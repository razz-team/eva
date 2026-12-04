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
) {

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
        Composed(executor, principal, retry, name, listOf(ChainStep.One(ChainUnit(uowFactory) { params() })))
}
