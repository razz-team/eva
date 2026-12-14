package com.razz.eva.repository

import com.razz.eva.domain.EntityKey
import com.razz.eva.domain.OwnedEntity
import com.razz.eva.persistence.executor.QueryExecutor
import com.razz.jooq.record.BaseEntityRecord
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Select
import org.jooq.Table
import org.jooq.impl.DSL
import kotlin.reflect.KClass

/**
 * The repository of an [OwnedEntity]. An owned entity's identity is its key, so [entityCondition] is [keyCondition]
 * over [OwnedEntity.key]: an update or a delete finds the row the key names, whatever else the entity holds.
 * [EntityRepos] refuses an owned entity class registered with any other repository, and a [JooqAggregateRepository]
 * loads the entities through an [OwnedEntitySpec] that names this repository.
 */
abstract class JooqOwnedEntityRepository<E : OwnedEntity<*, K>, K : EntityKey<E>, R : BaseEntityRecord>(
    queryExecutor: QueryExecutor,
    dslContext: DSLContext,
    private val table: Table<R>,
    internal val entityClass: KClass<E>,
) : JooqKeyDeletableEntityRepository<E, K, R>(queryExecutor, dslContext, table) {

    final override fun entityCondition(entity: E): Condition = keyCondition(entity.key())

    /**
     * The rows [condition] selects, rendered and run with the aggregate repository's DSLContext and executor, so the
     * entities are read where their root was. No LIMIT: a capped load gives a root a short snapshot, and then removing
     * a key it missed writes nothing and adding a stored key inserts it twice.
     */
    internal fun ownedSelect(condition: Condition): Select<R> = DSL.selectFrom(table).where(condition)

    internal fun entityOf(record: R): E = fromRecord(record)
}
