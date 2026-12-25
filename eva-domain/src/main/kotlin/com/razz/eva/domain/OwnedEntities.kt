package com.razz.eva.domain

import java.util.Objects
import kotlin.reflect.KClass

/**
 * The entities of one class an [Aggregate] owns, keyed by [OwnedEntity.key], with the ones the root was loaded with.
 * A mutator copies the holder like any other field, so what the root was loaded with travels with it. When the root
 * is added or updated, the entities that differ from those it was loaded with are written: a removed key is deleted,
 * a key whose entity changed is updated, and a new key is inserted.
 *
 * A holder a repository loaded iterates in an unspecified order; entities added later follow in the order they were
 * added. Two holders are equal when they hold equal entities of one class.
 */
class OwnedEntities<E : OwnedEntity<*, K>, K : EntityKey<E>> internal constructor(
    internal val entityClass: KClass<E>,
    // null for the holder of a new root, which has no stored rows
    private val loaded: Map<K, E>?,
    private val current: Map<K, E>,
) : Iterable<E> {

    val size: Int = current.size

    internal val isLoaded: Boolean = loaded != null

    operator fun get(key: K): E? = current[key]

    operator fun contains(key: K): Boolean = key in current

    /** Adds [entity], or replaces the entity held under its key. */
    operator fun plus(entity: E): OwnedEntities<E, K> =
        OwnedEntities(entityClass, loaded, LinkedHashMap(current).apply { put(entity.key(), entity) })

    operator fun minus(key: K): OwnedEntities<E, K> =
        OwnedEntities(entityClass, loaded, LinkedHashMap(current).apply { remove(key) })

    override fun iterator(): Iterator<E> = current.values.iterator()

    internal fun isChanged(): Boolean = loaded != current

    /** What a write of the root changes: every entity of a new root is inserted. */
    internal fun changes(): OwnedEntityChanges<E, K> {
        val before = loaded ?: mapOf()
        return OwnedEntityChanges(
            entityClass = entityClass,
            deleted = before.keys.filter { it !in current },
            updated = current.values.filter { entity -> before[entity.key()].let { it != null && it != entity } },
            added = current.filterKeys { it !in before }.values.toList(),
        )
    }

    /** The holder as its root holds it once written: what it holds now is what is stored. */
    internal fun rebased(): OwnedEntities<E, K> = OwnedEntities(entityClass, current, current)

    override fun equals(other: Any?): Boolean =
        other is OwnedEntities<*, *> && entityClass == other.entityClass && current == other.current

    override fun hashCode(): Int = Objects.hash(entityClass, current)

    // the count only: an entity's toString may carry personal data into logs and spans
    override fun toString(): String = "OwnedEntities(${entityClass.simpleName}, size = $size)"

    companion object {
        /** The holder of a new root: nothing stored, nothing held. */
        inline fun <reified E : OwnedEntity<*, K>, K : EntityKey<E>> none(): OwnedEntities<E, K> = none(E::class)

        @PublishedApi
        internal fun <E : OwnedEntity<*, K>, K : EntityKey<E>> none(entityClass: KClass<E>): OwnedEntities<E, K> =
            OwnedEntities(entityClass, null, mapOf())

        /** The holder of a stored root, holding what its repository loaded. Refuses two entities under one key. */
        internal fun <E : OwnedEntity<*, K>, K : EntityKey<E>> loaded(
            entityClass: KClass<E>,
            entities: List<E>,
        ): OwnedEntities<E, K> {
            val byKey = LinkedHashMap<K, E>()
            for (entity in entities) {
                check(byKey.put(entity.key(), entity) == null) {
                    "Two ${entityClass.simpleName} entities were loaded under one key: an owned entity's key must " +
                        "match the unique key of its table"
                }
            }
            return OwnedEntities(entityClass, byKey, byKey)
        }
    }
}

/** The entity writes one holder of a root asks for: keys to delete, entities to update, entities to insert. */
internal class OwnedEntityChanges<E : OwnedEntity<*, K>, K : EntityKey<E>>(
    val entityClass: KClass<E>,
    val deleted: List<K>,
    val updated: List<E>,
    val added: List<E>,
) {
    val isEmpty: Boolean = deleted.isEmpty() && updated.isEmpty() && added.isEmpty()
}
