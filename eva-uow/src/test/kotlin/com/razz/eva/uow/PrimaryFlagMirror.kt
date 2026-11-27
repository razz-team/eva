package com.razz.eva.uow

import com.razz.eva.persistence.PrimaryConnectionRequiredFlag
import kotlinx.coroutines.ThreadContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Tells code that cannot suspend, such as a plain params lambda, whether the coroutine it runs in carries
 * [PrimaryConnectionRequiredFlag]: kotlinx updates a thread context element each time a context with it is entered.
 */
internal class PrimaryFlagMirror : ThreadContextElement<Boolean?> {

    companion object Key : CoroutineContext.Key<PrimaryFlagMirror>

    override val key: CoroutineContext.Key<PrimaryFlagMirror> = Key

    private val flagged = ThreadLocal<Boolean?>()

    fun isFlagged(): Boolean = checkNotNull(flagged.get()) { "read outside a coroutine that carries the mirror" }

    override fun updateThreadContext(context: CoroutineContext): Boolean? {
        val previous = flagged.get()
        flagged.set(context[PrimaryConnectionRequiredFlag] != null)
        return previous
    }

    override fun restoreThreadContext(context: CoroutineContext, oldState: Boolean?) {
        flagged.set(oldState)
    }
}
