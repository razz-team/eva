package com.razz.eva.repository

import java.time.Duration
import java.time.Instant

data class TransactionalContext private constructor(
    internal val startedAt: Instant,
    /** The write is sent without waiting for its answer, with others behind it. */
    internal val sentTogether: Boolean,
) {

    operator fun plus(duration: Duration) =
        TransactionalContext(startedAt.plus(duration), sentTogether)

    operator fun minus(duration: Duration) =
        TransactionalContext(startedAt.minus(duration), sentTogether)

    internal fun asSentTogether() = TransactionalContext(startedAt, sentTogether = true)

    companion object {
        internal fun transactionalContext(startedAt: Instant): TransactionalContext {
            return TransactionalContext(startedAt, sentTogether = false)
        }
    }
}
