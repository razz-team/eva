package com.razz.eva.repository

import com.razz.eva.domain.CreatableEntity
import com.razz.eva.domain.DeletableEntity
import com.razz.eva.domain.EntityKey
import com.razz.eva.domain.Model
import com.razz.eva.domain.UpdatableEntity
import com.razz.eva.persistence.executor.PipeliningQueryExecutor
import com.razz.eva.persistence.executor.QueryExecutor
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.Table
import org.jooq.UpdateQuery
import kotlin.coroutines.Continuation
import kotlin.reflect.KClass

/** The repository methods a flush calls, one for each kind of change. */
internal enum class RepositoryWrite(private val method: String, private val written: KClass<*>) {
    ADD_MODEL("add", Model::class),
    UPDATE_MODEL("update", Model::class),
    TOUCH_MODEL("touch", Model::class),
    ADD_ENTITY("add", CreatableEntity::class),
    UPDATE_ENTITY("update", UpdatableEntity::class),
    DELETE_ENTITY("delete", DeletableEntity::class),
    DELETE_BY_KEY("delete", EntityKey::class),
    ;

    /**
     * Whether [repository] hands all of this write to its driver before it first waits, so the next write can be sent
     * behind it. Only eva's own methods are known to: an override may send a second statement, or wait before its
     * first.
     */
    fun sentAtOnceBy(repository: Any): Boolean = when (repository) {
        is AbstractJooqRepository<*, *, *, *, *> -> repository.pipelines && isEvasIn(repository)
        is JooqBaseEntityRepository<*, *> -> repository.pipelines && isEvasIn(repository)
        else -> false
    }

    private fun isEvasIn(repository: Any): Boolean = repository.javaClass
        .getMethod(method, TransactionalContext::class.java, written.java, Continuation::class.java)
        .declaringClass in EVAS_OWN

    private companion object {
        // the write methods of these classes, for one model or entity, send exactly one statement each
        private val EVAS_OWN = setOf(
            JooqBaseModelRepository::class.java,
            JooqAggregateRepository::class.java,
            JooqBaseEntityRepository::class.java,
            JooqUpdatableEntityRepository::class.java,
            JooqDeletableEntityRepository::class.java,
            JooqKeyDeletableEntityRepository::class.java,
        )
    }
}

/** As [RepositoryWrite.sentAtOnceBy], for the rows of a unit of work's events. */
internal fun EventRepository.sendsAtOnce(): Boolean = this is JooqEventRepository && pipelines

/**
 * Runs an update that must match a row. Sent together with other writes, a miss has to stop the ones behind it, which
 * the caller's exception would do too late.
 */
internal suspend fun <R : Record> QueryExecutor.executeUpdate(
    context: TransactionalContext,
    dslContext: DSLContext,
    updateQuery: UpdateQuery<R>,
    table: Table<R>,
): List<R> = if (context.sentTogether && this is PipeliningQueryExecutor) {
    executeStoreOrAbort(dslContext = dslContext, jooqQuery = updateQuery, table = table)
} else {
    executeStore(dslContext = dslContext, jooqQuery = updateQuery, table = table)
}
