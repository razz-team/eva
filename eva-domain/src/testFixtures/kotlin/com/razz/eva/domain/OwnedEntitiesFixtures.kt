package com.razz.eva.domain

import kotlin.reflect.KClass

/** A holder as a repository loads it for a stored aggregate, for specs that build a stored aggregate in memory. */
inline fun <reified E : OwnedEntity<*, K>, K : EntityKey<E>> loadedOwnedEntities(vararg entities: E): OwnedEntities<E, K> =
    loadedOwnedEntities(E::class, entities.toList())

@PublishedApi
internal fun <E : OwnedEntity<*, K>, K : EntityKey<E>> loadedOwnedEntities(
    entityClass: KClass<E>,
    entities: List<E>,
): OwnedEntities<E, K> = OwnedEntities.loaded(entityClass, entities)
