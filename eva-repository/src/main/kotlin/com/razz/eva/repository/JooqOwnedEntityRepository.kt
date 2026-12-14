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
 * over [OwnedEntity.key]: an update or a delete finds the row the key names, whatever else the entity holds. A key
 * that names more than one row fails the write, and its transaction rolls back. A delete that matches no row is
 * accepted, so a row a cascade from another owned table removed first does not fail its root's write.
 * [EntityRepos] refuses an owned entity class registered with any other repository, and a [JooqAggregateRepository]
 * loads the entities through an [OwnedEntitySpec] that names this repository.
 */
@Suppress("INAPPLICABLE_JVM_NAME")
abstract class JooqOwnedEntityRepository<E : OwnedEntity<*, K>, K : EntityKey<E>, R : BaseEntityRecord>(
    private val queryExecutor: QueryExecutor,
    private val dslContext: DSLContext,
    private val table: Table<R>,
    internal val entityClass: KClass<E>,
) : JooqKeyDeletableEntityRepository<E, K, R>(queryExecutor, dslContext, table) {

    final override fun entityCondition(entity: E): Condition = keyCondition(entity.key())

    // An update of more rows than one fails already; a delete would remove another root's rows without its version.
    final override suspend fun delete(context: TransactionalContext, key: K): Boolean {
        val deleted = queryExecutor.executeQuery(dslContext, dslContext.deleteFrom(table).where(keyCondition(key)))
        check(deleted <= 1) {
            "A ${entityClass.simpleName} key deleted $deleted rows: an owned entity's key names exactly one row of " +
                "its table, so it includes the owner's id"
        }
        return deleted == 1
    }

    @JvmName("deleteByKeys")
    final override suspend fun delete(context: TransactionalContext, keys: List<K>): Int =
        keys.count { delete(context, it) }

    final override suspend fun delete(context: TransactionalContext, entity: E): Boolean =
        delete(context, entity.key())

    final override suspend fun delete(context: TransactionalContext, entities: List<E>): Int =
        delete(context, entities.map { it.key() })

    /**
     * The rows [condition] selects, rendered and run with the aggregate repository's DSLContext and executor, so the
     * entities are read where their root was. No LIMIT: a capped load gives a root a short snapshot, and then removing
     * a key it missed writes nothing and adding a stored key inserts it twice.
     */
    internal fun ownedSelect(condition: Condition): Select<R> = DSL.selectFrom(table).where(condition)

    internal fun entityOf(record: R): E = fromRecord(record)
}
