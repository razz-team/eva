package com.razz.eva.domain

/**
 * [Queries] whose [get] throws the model's own [notFound] when [find] has no model for the id.
 *
 * An interface that extends this one must not override [get]: Kotlin renames a function that takes a value class id,
 * so a mock that stubs it misses the calls made through [Queries].
 */
interface LookupQueries<MID : ModelId<out Comparable<*>>, out M : Model<MID, *>> : Queries<MID, M> {

    fun notFound(id: MID): RuntimeException

    override suspend fun get(id: MID): M = find(id) ?: throw notFound(id)
}
