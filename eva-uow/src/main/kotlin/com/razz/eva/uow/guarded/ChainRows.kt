package com.razz.eva.uow.guarded

import com.razz.eva.IdempotencyKey
import com.razz.eva.domain.ModelEvent
import com.razz.eva.domain.ModelId
import com.razz.eva.domain.Principal
import com.razz.eva.persistence.PersistenceException
import com.razz.eva.persistence.PersistenceException.UniqueModelRecordViolationException
import com.razz.eva.persistence.PersistenceException.UniqueUowEventRecordViolationException
import com.razz.eva.uow.Changes
import com.razz.eva.uow.ModelChange
import com.razz.eva.uow.PersistOrder
import com.razz.eva.uow.PersistedRow
import com.razz.eva.uow.checkOwnedEntityOrder
import java.util.Collections
import java.util.IdentityHashMap

/** What an attempt writes: the units it ran, the chain's changes, the order they are written in, and the rows. */
internal class ChainWrite<P : Principal<*>>(val ran: List<Ran<P>>, name: String) {
    // every unit's changes hold every earlier unit's, so the last unit's are the chain's
    val final: Changes<*> = ran.last().changes
    val order: PersistOrder = chainOrder(name, ran.map { it.changes.persistOrder })
    val rows: List<PersistedRow<*>> = rowsOf(ran, final)

    init {
        checkOwnedEntityOrders(ran)
    }
}

/**
 * Judges each unit of a chain by its own persist order, over the aggregates it wrote itself: the ones its changes hold
 * as another instance than the unit before held, or that the unit before did not hold. A unit's block starts from the
 * instances the unit before held, so a unit that only keeps what an earlier one wrote is not judged for it, and a unit
 * refused alone is refused in any chain.
 */
internal fun checkOwnedEntityOrders(ran: List<Ran<*>>) {
    var previous = mapOf<ModelId<out Comparable<*>>, ModelChange>()
    for (unit in ran) {
        val changes = unit.changes.modelChangesToPersist
        val wrote = changes.filter { change -> previous[change.id].let { it == null || it.model !== change.model } }
        checkOwnedEntityOrder(wrote, unit.changes.persistOrder, unit.uow.name())
        previous = changes.associateBy { it.id }
    }
}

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

/**
 * How a fresh attempt finds a unit an earlier attempt dropped, before its block runs: a keyed unit by its name and key,
 * which is what its row dedupes on, and an unkeyed `then` step by its place in the chain. A `thenEach` item has no
 * such identity: its place moves when the items are listed again, and its item is read anew in each attempt.
 */
internal sealed interface SkipIdentity {
    data class Keyed(val uowName: String, val key: IdempotencyKey) : SkipIdentity
    data class Step(val index: Int) : SkipIdentity
}

/**
 * The unit of a chain of more than one unit that a failed write belongs to, whose `onFailure` answers it, or null when
 * no single unit owns it. A row's unique violation belongs to the unit the row was written for. A model's unique
 * violation belongs to the one unit whose row holds events for that model; under
 * [PersistOrder.Unspecified] the repositories write a batch per exact class and kind of change and name the batch's
 * first model, so it belongs to the one unit whose row holds events for any model of that batch.
 */
internal fun <P : Principal<*>> ownerOf(ex: PersistenceException, write: ChainWrite<P>): Ran<P>? = when {
    ex is UniqueUowEventRecordViolationException -> write.ran.singleOrNull { it.rowId.uuidValue() == ex.uowId }
    ex is UniqueModelRecordViolationException -> {
        val batch = batchOf(ex.modelId, write.final, write.order)
        write.ran.indices
            .filter { unit -> write.rows[unit].modelEvents.any { it.modelId in batch } }
            .singleOrNull()
            ?.let { write.ran[it] }
    }
    else -> null
}

/**
 * The unit whose `onFailure` answers a chain's failed write, or null when the failure is rethrown: no unit of an
 * all-or-nothing chain, the unit of a one-unit chain, and otherwise the owner, if the run can still drop it.
 */
internal fun <P : Principal<*>> askedFor(
    ex: PersistenceException,
    chain: Composed<P, *>,
    write: ChainWrite<P>,
    listed: Int,
    dropped: Map<SkipIdentity, Any>,
): Ran<P>? = when {
    chain.allOrNothing -> null
    // a one-unit chain's unit answers every failure, as execute's does
    chain.isOneUnit -> write.ran.single()
    else -> ownerOf(ex, write)?.takeIf { owner ->
        // a run drops no more units than the failed attempt listed; a dropped unit is kept before its block runs again
        owner.identity != null && dropped.size < listed
    }
}

private fun batchOf(modelId: ModelId<*>, final: Changes<*>, order: PersistOrder): Set<ModelId<*>> {
    val named = final.modelChangesToPersist.firstOrNull { it.id == modelId } ?: return setOf()
    return when (order) {
        PersistOrder.Unspecified -> final.modelChangesToPersist
            .filter { it::class == named::class && it.model::class == named.model::class }
            .mapTo(mutableSetOf()) { it.id }
        PersistOrder.Registration, is PersistOrder.Custom -> setOf(modelId)
    }
}
