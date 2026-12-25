package com.razz.eva.persistence.executor

/**
 * A [QueryExecutor] that hands a statement to its driver before the call first suspends, so statements started one
 * after the other, without waiting for their answers, reach the database in that order. A wrapper that is only a
 * [QueryExecutor] promises nothing like that, so eva sends the writes behind it one at a time.
 */
interface PipeliningQueryExecutor : QueryExecutor
