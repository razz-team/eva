package com.razz.eva.domain

/**
 * An event that consumers read back as its class. Annotate it with [Wire]. Every property of the class is published, so
 * an event that has something to hide stays a plain [ModelEvent].
 */
interface VersionedEvent<ID : ModelId<out Comparable<*>>> : ModelEvent<ID> {

    /**
     * Returns `Nothing`, so an event with a hand-written JSON, which nobody would publish, does not compile. Below a
     * parent that has one, Kotlin demands an override. Let it be
     * `override fun integrationEvent(): Nothing = super<VersionedEvent>.integrationEvent()`.
     */
    override fun integrationEvent(): Nothing = throw UnsupportedOperationException(
        "${eventName()} is a versioned event: UowEvent.integrationEvents has its JSON together with its version",
    )
}
