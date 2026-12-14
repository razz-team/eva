package com.razz.eva.uow

import com.razz.eva.domain.Model

/**
 * The order in which a unit of work's model writes reach the database. It is part of the unit of work's
 * [BaseUnitOfWork.Configuration]. Model events keep registration order whatever the order is. In [Registration]
 * and [Custom] order the entity changes are written after the model changes: first the owned entities of the
 * aggregates the unit adds or updates, every delete, then every update, then every insert, and then the entity changes
 * the unit registered, in registration order. A unit that adds or updates an aggregate that owns entities needs
 * [Registration] or a [Custom] order.
 */
sealed interface PersistOrder {

    /** As registered, one write after the other. The default. */
    data object Registration : PersistOrder

    /**
     * A [Comparator] of models. The changes are sorted by it, stably: models it ranks equal keep their registration
     * order. Written one after the other, never batched. The models are the flattened changes (each aggregate root
     * followed by its owned models, and the models a block keeps with `notChanged`); under composition they include the
     * parent's and sibling units' rows, so a row ranked first also moves before rows a parent registered earlier. Model
     * events keep registration order.
     *
     * Rank the models the order is about, put every other model in one rank of its own, and return 0 between two
     * models of that rank. [compare] must be a total order: an inconsistent one can fail the write before it
     * starts, with "Comparison method violates its general contract". A comparator that ranks a new owned model
     * before its new root breaks a foreign key that registration order kept.
     *
     * Implement it as a named object (one instance) or a data class: composition compares orders with `==`. An
     * order built for each unit of work, such as an anonymous object or a capturing lambda, equals only itself.
     */
    fun interface Custom : PersistOrder, Comparator<Model<*, *>>

    /**
     * No order is promised: model writes are batched per model class, updates before inserts, entity writes per
     * entity class and kind, and the batches run in parallel where the transaction manager pipelines. A unit that
     * adds or updates an aggregate that owns entities is refused in this order.
     */
    data object Unspecified : PersistOrder
}

/**
 * The changes in the order they are written, for the write and for `verifyInOrder`, so the two cannot disagree.
 * [PersistOrder.Unspecified] promises no order, so its changes are listed as registered.
 */
internal fun List<ModelChange>.inWriteOrder(order: PersistOrder): List<ModelChange> = when (order) {
    PersistOrder.Registration -> this
    PersistOrder.Unspecified -> this
    is PersistOrder.Custom -> sortedWith(compareBy(order) { it.model })
}
