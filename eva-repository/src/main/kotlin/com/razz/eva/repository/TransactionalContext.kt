package com.razz.eva.repository

import java.time.Duration
import java.time.Instant

data class TransactionalContext private constructor(
    internal val startedAt: Instant,
    /** The write is sent without waiting for its answer, with others behind it. */
    internal val sentTogether: Boolean,
) {

    operator fun plus(duration: Duration) =
        copy(startedAt = startedAt.plus(duration))

    operator fun minus(duration: Duration) =
        copy(startedAt = startedAt.minus(duration))

    internal fun asSentTogether() = copy(sentTogether = true)

    companion object {
        internal fun transactionalContext(startedAt: Instant): TransactionalContext {
            return TransactionalContext(startedAt, sentTogether = false)
        }
    }
}
