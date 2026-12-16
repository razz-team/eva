package com.razz.eva.uow.guarded

import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelId
import com.razz.eva.persistence.PersistenceException.StaleRecordException
import com.razz.eva.uow.AddModel
import com.razz.eva.uow.Changes
import com.razz.eva.uow.NoopModel
import com.razz.eva.uow.PersistOrder
import com.razz.eva.uow.PersistedLookup
import com.razz.eva.uow.TouchModel
import com.razz.eva.uow.UpdateModel
import com.razz.eva.uow.WriteTxScope
import com.razz.eva.uow.modelsIn

// What the next unit of a chain may not register: the guarded models the changes so far add or update, each as the
// instance their flattened view holds, so an earlier unit's aggregate still owns what was locked.
internal fun locksOf(changes: Changes<*>, guarding: Guarding): Map<ModelId<out Comparable<*>>, Model<*, *>> =
    changes.modelChangesToPersist
        .filter { change ->
            when (change) {
                is AddModel<*, *>, is UpdateModel<*, *> -> guarding.canBeGuarded(change.model::class)
                is NoopModel, is TouchModel<*, *> -> false
            }
        }
        .associate { it.id to it.model }

// The units of a chain share the first unit's Guarding, so the locks it picks cover every unit's guarded models. Each
// unit is checked against the unit before it ([before]), and so against the first.
internal fun checkSameGuarding(uow: GuardedUnitOfWork<*, *, *, *>, before: GuardedUnitOfWork<*, *, *, *>?) {
    check(before == null || uow.guarding() === before.guarding()) {
        "${uow.label()} holds another Guarding than the first unit of its chain. The units of a chain share one " +
            "Guarding, the application's"
    }
}

// A chain writes in one FLUSH transaction and roundtrips every result, so it refuses a unit configured otherwise.
internal fun checkChainConfiguration(uow: GuardedUnitOfWork<*, *, *, *>) {
    check(uow.configuration().writeTxScope == WriteTxScope.FLUSH) {
        "${uow.label()} is configured with WriteTxScope.FULL_UOW, and a chain writes in one transaction opened for " +
            "the flush: run it with execute, or configure it with WriteTxScope.FLUSH"
    }
    check(uow.configuration().returnRoundtrippedModels) {
        "${uow.label()} is configured with returnRoundtrippedModels = false, and a chain returns every result " +
            "roundtripped: run it with execute, or drop that setting"
    }
}

// One order for the whole chain: a custom one that every unit with one agrees on, and that no unit refuses with
// Unspecified; otherwise registration order, unless every unit leaves its order unspecified.
internal fun chainOrder(name: String, orders: List<PersistOrder>): PersistOrder {
    val custom = orders.filterIsInstance<PersistOrder.Custom>().distinct()
    check(custom.size <= 1 && (custom.isEmpty() || PersistOrder.Unspecified !in orders)) {
        "${name.ifEmpty { "A chain" }} writes in one order, and its units carry $orders. Give its units one " +
            "PersistOrder.Custom, a named object or a data class, or none"
    }
    val unspecified = orders.all { it == PersistOrder.Unspecified }
    return custom.singleOrNull() ?: if (unspecified) PersistOrder.Unspecified else PersistOrder.Registration
}

// Builds a unit's result over the chain's changes in memory, before anything is written, as the roundtrip builds it
// over the written rows after: a roundtrip { } builder runs, and a bare model or a collection's models must resolve
// to the class of the instance the result holds. The default roundtrip rebuilds no other container, so one that
// holds a model is refused.
internal fun checkChainResult(unitName: String, changes: Changes<*>, final: Changes<*>) {
    val byId = final.modelChangesToPersist.associateBy { it.id }
    val builder = changes.resultBuilder
    if (builder != null) {
        val _ = builder(PersistedLookup { byId[it]?.model })
        return
    }
    val label = unitName.ifEmpty { "A guarded unit of work" }
    val roundtripped = when (val result = changes.result) {
        is Model<*, *> -> listOf(result)
        is Collection<*> -> result.filterIsInstance<Model<*, *>>().also {
            check(result.all { element -> element is Model<*, *> || modelsIn(element).isEmpty() }) {
                containerResult(label)
            }
        }
        else -> listOf<Model<*, *>>().also { check(modelsIn(result).isEmpty()) { containerResult(label) } }
    }
    roundtripped
        .mapNotNull { model -> byId[model.id()]?.takeIf { it !is NoopModel }?.let { model to it.model } }
        .forEach { (model, written) ->
            check(model::class.isInstance(written)) {
                "$label returns model [${model.id().stringValue()}] as a ${model::class.simpleName}, and a later " +
                    "unit of its chain left it a ${written::class.simpleName}, which the result would not hold. " +
                    "Build the result with roundtrip { }, asking for a type both share"
            }
        }
}

private fun containerResult(label: String) =
    "$label returns models in a container the default roundtrip does not rebuild, so they would come back as they " +
        "were before the write. In a chain, build such a result with roundtrip { }"

// Two units that registered one model at two versions decided on two stored states of it: the chain retries.
internal fun checkVersions(final: Changes<*>) {
    val conflicts = checkNotNull(final.accumulator).changesAtAnotherVersion()
    if (conflicts.isNotEmpty()) {
        throw StaleRecordException(
            conflicts.mapTo(mutableSetOf()) { it.id },
            conflicts.first().model::class.simpleName ?: "unknown",
        )
    }
}
