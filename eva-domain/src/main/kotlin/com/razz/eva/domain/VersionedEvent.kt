package com.razz.eva.domain

import kotlinx.serialization.json.JsonObject

/**
 * An event that consumers read back as its class. Annotate it with [Wire], and do not write `integrationEvent()`: every
 * property is published, so an event that has something to hide stays a plain [ModelEvent].
 */
interface VersionedEvent<ID : ModelId<out Comparable<*>>> : ModelEvent<ID> {

    override fun integrationEvent(): JsonObject = throw UnsupportedOperationException(
        "${eventName()} is a versioned event: UowEvent.integrationEvents has its JSON together with its version",
    )
}
