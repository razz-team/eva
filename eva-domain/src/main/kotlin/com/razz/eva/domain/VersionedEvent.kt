package com.razz.eva.domain

import kotlinx.serialization.json.JsonObject

/**
 * An event that consumers read back as its class. Annotate it with [Wire], and do not write `integrationEvent()`: every
 * property of the class is published, so an event that has something to hide stays a plain [ModelEvent].
 *
 * Below a parent that has an `integrationEvent()`, Kotlin demands one here too. Then let it be
 * `super<VersionedEvent>.integrationEvent()`.
 */
interface VersionedEvent<ID : ModelId<out Comparable<*>>> : ModelEvent<ID> {

    override fun integrationEvent(): JsonObject = throw UnsupportedOperationException(
        "${eventName()} is a versioned event: UowEvent.integrationEvents has its JSON together with its version",
    )
}
