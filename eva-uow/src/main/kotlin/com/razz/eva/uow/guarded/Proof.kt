package com.razz.eva.uow.guarded

import com.razz.eva.domain.Model
import com.razz.eva.domain.Principal
import com.razz.eva.uow.InstantiationContext
import java.util.concurrent.atomic.AtomicReference

/**
 * The application's record that it allowed [principal] to do [action] to [target], as [target] was at that time.
 * The application creates one where it checks permissions; eva never creates one. To use it, wrap it in a [Proven]
 * with `proven(proof, reload)` in the params of a guarded unit of work. One proof runs one unit of work: the params
 * of one attempt wrap it once, and only a later attempt of the same run can wrap it again. On a retry eva loads the
 * model again and calls [checkAgain]. [L] is the type the reload loads, and [M] the type the attempts write: a proof
 * whose check admits only some states of [L] can declare [M] as the type of those states, and the unit of work then
 * reads an [M]. A proof that does not narrow declares the same type twice.
 */
abstract class Proof<L : Model<*, *>, M : L> {

    /** The principal the action was allowed for. A subclass may narrow the type. */
    abstract val principal: Principal<*>

    /** The action that was allowed. A subclass may narrow the type to the application's action type. */
    abstract val action: Action

    /**
     * The model the action was allowed on. It must be the stored model, with no unsaved changes. The first attempt
     * writes this model.
     */
    abstract val target: M

    /**
     * Called on a retry with [reloaded], the model as it is stored now. Check again that [principal] may do [action]
     * to it, and throw if not. Return [reloaded] itself, as the type the attempt writes: eva refuses another instance,
     * an equal one included.
     */
    abstract suspend fun checkAgain(reloaded: L): M

    private val lastUse = AtomicReference<Use?>(null)

    private class Use(val run: InstantiationContext.Run, val attempt: Int)

    // A proof runs units of one run only, and at most one unit in each attempt.
    internal fun wrapIn(run: InstantiationContext.Run, attempt: Int, action: String) {
        val last = lastUse.get()
        check(last == null || last.run === run) {
            "This proof for $action was already used to run a unit of work. One proof runs one unit of work: " +
                "get a new proof for another run"
        }
        check(last == null || last.attempt < attempt) {
            "This proof for $action already runs a unit of work in this attempt. One proof runs one unit of work: " +
                "get a proof for each"
        }
        check(lastUse.compareAndSet(last, Use(run, attempt))) {
            "This proof for $action was wrapped for another unit of work at the same time. One proof runs one unit " +
                "of work: get a proof for each"
        }
    }
}
