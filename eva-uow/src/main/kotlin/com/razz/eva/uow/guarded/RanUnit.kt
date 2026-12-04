package com.razz.eva.uow.guarded

import com.razz.eva.uow.UowParams

/**
 * A unit whose block ran in the chain's last attempt: dropped and skipped units are not listed. [name] is the unit's
 * `name()`, and [params] the params its block ran with, built in that attempt.
 */
class RanUnit internal constructor(val name: String, val params: UowParams<*>)
