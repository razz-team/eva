package com.razz.eva.domain

/**
 * A model that owns other models and entities, persisted with it in one transaction. [ownedModels] are written as
 * their own changes. [ownedEntities] holds one [OwnedEntities] per entity class: when the aggregate is added or
 * updated, what each holder changed since the aggregate was loaded is written after the model changes.
 *
 * A holder's state is tied to the aggregate's: a new aggregate holds [OwnedEntities.none] and adds to it, a stored
 * one holds what its repository loaded, and a stored aggregate that raised no event holds the entities it was loaded
 * with. So the mutator that changes the entities raises an event, as for any other write to the aggregate, and its
 * write checks the aggregate's version.
 */
abstract class Aggregate<ID : ModelId<out Comparable<*>>, E : ModelEvent<ID>>(
    id: ID,
    modelState: ModelState<ID, E>,
    private val ownedModels: List<Model<*, *>>,
    private val ownedEntities: List<OwnedEntities<*, *>>,
) : Model<ID, E>(id, modelState) {

    init {
        val classes = ownedEntities.map { it.entityClass }
        check(classes.size == classes.toSet().size) {
            "Aggregate [${id.stringValue()}] holds two OwnedEntities of one entity class: hold one per class"
        }
        for (holder in ownedEntities) {
            val entityName = holder.entityClass.simpleName
            when (modelState) {
                is ModelState.NewState -> check(!holder.isLoaded) {
                    "Aggregate [${id.stringValue()}] is new and holds $entityName entities loaded for a stored " +
                        "aggregate: a new aggregate starts from OwnedEntities.none()"
                }
                is ModelState.DirtyState -> check(holder.isLoaded) { notLoaded(id, entityName) }
                is ModelState.PersistentState -> {
                    check(holder.isLoaded) { notLoaded(id, entityName) }
                    check(!holder.isChanged()) {
                        "Aggregate [${id.stringValue()}] holds $entityName entities that differ from those it was " +
                            "loaded with, and raised no event: raise one in the mutator that changes them"
                    }
                }
            }
            for (entity in holder) {
                check(entity.ownerId() == id) {
                    "Aggregate [${id.stringValue()}] holds a $entityName entity owned by " +
                        "[${entity.ownerId().stringValue()}]: an aggregate holds only the entities it owns"
                }
            }
        }
    }

    internal fun ownedModels(): List<Model<*, *>> = ownedModels

    internal fun ownedEntities(): List<OwnedEntities<*, *>> = ownedEntities

    private fun notLoaded(id: ID, entityName: String?) =
        "Aggregate [${id.stringValue()}] is stored and holds $entityName entities its repository did not load: a " +
            "stored aggregate holds the OwnedEntities it was loaded with"
}
