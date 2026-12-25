package com.razz.eva.persistence.executor

import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.StoreQuery
import org.jooq.Table

/**
 * A [QueryExecutor] that hands a statement to its driver before the call first suspends, so statements started one
 * after the other, without waiting for their answers, reach the database in that order. A wrapper that is only a
 * [QueryExecutor] promises nothing like that, so eva sends the writes behind it one at a time.
 */
interface PipeliningQueryExecutor : QueryExecutor {

    /**
     * As [executeStore] with every column of [table] returned. If the statement writes no row, the database also
     * refuses whatever follows in the transaction, its commit included, so statements already sent behind this one
     * neither run nor take locks.
     */
    suspend fun <RIN : Record, ROUT : Record> executeStoreOrAbort(
        dslContext: DSLContext,
        jooqQuery: StoreQuery<RIN>,
        table: Table<ROUT>,
    ): List<ROUT>
}
