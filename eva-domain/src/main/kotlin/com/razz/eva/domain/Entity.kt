package com.razz.eva.domain

/**
 * Base class for Entity types.
 *
 * Unlike [Model], entities have no explicit identity field - their identity
 * is determined by content equality (typically implemented as data classes).
 * Entities also have no lifecycle (state/events).
 */
abstract class Entity

/**
 * Base class for entities that can be created (inserted) via Unit of Work.
 */
abstract class CreatableEntity : Entity()

/**
 * Base class for entities that can be updated via Unit of Work.
 * Updatable entities must also be creatable (you need to create an entity before you can update it).
 */
abstract class UpdatableEntity : CreatableEntity()

/**
 * Base class for entities that can be deleted via Unit of Work.
 * Deletable entities are also updatable and creatable.
 */
abstract class DeletableEntity : UpdatableEntity()

/**
 * An entity an [Aggregate] owns. It is loaded with its root, held in an [OwnedEntities], and written only when its
 * root is added or updated. [ownerId] is the id of that root. [key] names exactly one row of the entity's table, so it
 * includes the owner's id: its repository finds the row by the key alone. A delete by key that matches no row is
 * accepted, and one that matches more than one row fails.
 */
abstract class OwnedEntity<MID : ModelId<out Comparable<*>>, K : EntityKey<*>> : DeletableEntity() {

    abstract fun ownerId(): MID

    abstract fun key(): K
}
