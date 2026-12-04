package com.razz.eva.uow.guarded

/**
 * Told once, before [Composed.execute] rethrows, which units the failing attempt ran.
 *
 * A unit ran when its block started in that attempt: the executor built the unit, its params lambda returned, no
 * earlier attempt dropped it, and its `tryPerform` was called. The unit whose block threw is listed. A unit whose
 * factory, checks or params lambda threw is not, nor is any unit after the failure, a unit an earlier attempt dropped
 * (its kept answer stands in for it), or a unit of an earlier attempt. [units] are in the order their blocks started,
 * and empty when the attempt failed before any block started, for example in the first params or items lambda.
 *
 * It is not told when the chain returns, which includes a failure that a unit's `onFailure` answered. It runs after
 * the write's transaction has ended: rolled back, or committed when the failure came after the write, in publishing a
 * row or building a result. It runs in the caller's coroutine context, without the primary-read flag the blocks and
 * lambdas run under. [ex] is the exception `execute` then throws, the same instance. If [ran] throws, its exception is
 * added to [ex] as suppressed, and [ex] is rethrown. It is told on cancellation too, where [ex] is the
 * `CancellationException` and suspending work in [ran] fails and is added as suppressed. An `Error` is not told.
 */
fun interface ChainFailed {
    suspend fun ran(units: List<RanUnit>, ex: Exception)
}

// A listener's failure never replaces the chain's: it goes on [ex] as suppressed.
internal suspend fun ChainFailed.tell(units: List<RanUnit>, ex: Exception) {
    try {
        ran(units, ex)
    } catch (listener: Exception) {
        if (listener !== ex) ex.addSuppressed(listener)
    }
}
