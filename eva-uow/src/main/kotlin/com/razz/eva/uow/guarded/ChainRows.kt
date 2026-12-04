package com.razz.eva.uow.guarded

import com.razz.eva.IdempotencyKey
import com.razz.eva.domain.ModelEvent
import com.razz.eva.domain.ModelId
import com.razz.eva.uow.Changes
import com.razz.eva.uow.ModelChange
import com.razz.eva.uow.PersistedRow
import java.util.Collections
import java.util.IdentityHashMap

/**
 * The rows of a chain's attempt, one for each unit it ran, in run order. Each event the chain writes goes to the row of
 * the first unit whose changes hold that instance: a unit's block starts from the changes of the unit before, and the
 * merge accepts a model's events only as an extension of the list it held, so that unit raised it.
 */
internal fun rowsOf(ran: List<Ran<*>>, final: Changes<*>): List<PersistedRow<*>> {
    val held = ran.map { unit ->
        Collections.newSetFromMap(IdentityHashMap<ModelEvent<*>, Boolean>()).apply {
            unit.changes.modelChangesToPersist.forEach { addAll(it.modelEvents) }
        }
    }
    val split = ran.map { mutableListOf<ModelEvent<out ModelId<out Comparable<*>>>>() }
    final.modelChangesToPersist.flatMap(ModelChange::modelEvents).forEach { event ->
        split[held.indexOfFirst { event in it }] += event
    }
    return ran.zip(split) { unit, events -> unit.prepared.row(unit.rowId, events) }
}

/**
 * The idempotency keys of one attempt. A row's key dedupes under its unit's name, and the first of two units with
 * one name and key would be the stored row the second must answer from, which the chain does not store before it ends.
 */
internal class ChainKeys {
    private val seen = mutableSetOf<Pair<String, IdempotencyKey>>()

    fun admit(uow: GuardedUnitOfWork<*, *, *, *>, key: IdempotencyKey) {
        check(seen.add(uow.name() to key)) {
            "${uow.label()} carries the idempotency key ${key.stringValue()}, and an earlier unit of its chain with " +
                "the same name carries it too. A chain writes one row per unit, deduped on name and key: give each " +
                "unit its own key"
        }
    }
}
