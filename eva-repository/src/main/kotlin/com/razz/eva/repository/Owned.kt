package com.razz.eva.repository

import com.razz.eva.domain.EntityKey
import com.razz.eva.domain.Model
import com.razz.eva.domain.OwnedEntities
import com.razz.eva.domain.OwnedEntity
import kotlin.reflect.KClass

/**
 * What [JooqAggregateRepository.fromRecord] builds an aggregate's owned parts from: the [models] its
 * [OwnedModelSpec]s loaded, and one [OwnedEntities] for each [OwnedEntitySpec]. Pass each holder to the aggregate as
 * [entities] returns it: the repository checks that the aggregate holds it.
 */
class Owned internal constructor(
    val models: List<Model<*, *>>,
    @PublishedApi internal val entitiesByClass: Map<KClass<*>, OwnedEntities<*, *>>,
) {

    inline fun <reified E : OwnedEntity<*, K>, K : EntityKey<E>> entities(): OwnedEntities<E, K> {
        val holder = checkNotNull(entitiesByClass[E::class]) {
            "No OwnedEntitySpec loads ${E::class.simpleName} entities: list one in the aggregate repository's " +
                "ownedEntitySpecs"
        }
        @Suppress("UNCHECKED_CAST")
        return holder as OwnedEntities<E, K>
    }
}
