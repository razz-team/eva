package com.razz.eva.repository

import com.razz.eva.domain.DeletableEntity
import com.razz.eva.persistence.executor.QueryExecutor
import com.razz.jooq.record.BaseEntityRecord
import org.jooq.DSLContext
import org.jooq.Table

abstract class JooqDeletableEntityRepository<E : DeletableEntity, R : BaseEntityRecord>(
    private val queryExecutor: QueryExecutor,
    private val dslContext: DSLContext,
    private val table: Table<R>,
) : JooqUpdatableEntityRepository<E, R>(queryExecutor, dslContext, table),
    DeletableEntityRepository<E> {

    override suspend fun delete(context: TransactionalContext, entity: E): Boolean {
        val deleteQuery = dslContext.deleteFrom(table)
            .where(entityCondition(entity))
        val deleted = queryExecutor.executeQuery(
            dslContext = dslContext,
            jooqQuery = deleteQuery,
        )
        return deleted > 0
    }
}
