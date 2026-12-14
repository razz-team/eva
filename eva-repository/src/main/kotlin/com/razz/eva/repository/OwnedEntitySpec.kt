package com.razz.eva.repository

import com.razz.eva.domain.EntityKey
import com.razz.eva.domain.ModelId
import com.razz.eva.domain.OwnedEntities
import com.razz.eva.domain.OwnedEntity
import com.razz.jooq.record.BaseEntityRecord
import org.jooq.TableField

/**
 * How a [JooqAggregateRepository] loads the entities of one class its aggregates own: every row of [repository]'s
 * table whose [ownedBy] column holds the id of a loaded aggregate. One select serves every aggregate a read loads.
 */
class OwnedEntitySpec<ID, MID, E, K, ER>(
    internal val repository: JooqOwnedEntityRepository<E, K, ER>,
    internal val ownedBy: TableField<ER, ID>,
) where MID : ModelId<out Comparable<*>>,
      E : OwnedEntity<MID, K>,
      K : EntityKey<E>,
      ER : BaseEntityRecord {

    internal val entityClass = repository.entityClass

    internal fun loaded(entities: List<E>): OwnedEntities<E, K> = OwnedEntities.loaded(entityClass, entities)
}
