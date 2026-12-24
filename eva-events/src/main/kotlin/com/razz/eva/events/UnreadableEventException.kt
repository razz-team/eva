package com.razz.eva.events

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.MissingFieldException

/**
 * An event that was meant for this reader and that it cannot read. Do not skip it: that loses a change. The message
 * says which side to fix, and nothing in the exception holds data of the event.
 */
sealed class UnreadableEventException(message: String) : RuntimeException(message) {

    /** It was written before the event was versioned, or whoever received it did not pass its version on. */
    class NotVersionedException(event: String) : UnreadableEventException(
        "$event has no version: it is older than the event's first pin, or its consumer did not pass the version on",
    )

    class TooNewException(event: String, written: EventVersion, known: Int) : UnreadableEventException(
        "$event was written as version ${written.number}, readable since ${written.readableSince}, and this reader " +
            "knows $known: deploy the reader",
    )

    class TooOldException(event: String, written: EventVersion, readsSince: Int) : UnreadableEventException(
        "$event was written as version ${written.number}, and this reader understands $readsSince and later",
    )

    class RepinnedException(event: String, written: EventVersion, known: Int) : UnreadableEventException(
        "$event was written as version ${written.number}, and the pins of its writer are not those of this reader, " +
            "which knows $known: a pin was replaced or removed after it was deployed",
    )

    class IncompleteException(event: String, written: EventVersion, missing: String) : UnreadableEventException(
        "$event was written as version ${written.number} without $missing, which this reader knows: a field can only " +
            "be removed with a WIDENING pin",
    )

    /** It has the stack trace of what went wrong and not its message, which can hold data of the event. */
    class MalformedException(event: String, written: EventVersion, known: Int, reason: Exception) :
        UnreadableEventException(
            "$event was written as version ${written.number} and cannot be read as version $known: ${nameOf(reason)}",
        ) {
        init {
            stackTrace = reason.stackTrace
        }
    }

    private companion object {

        @OptIn(ExperimentalSerializationApi::class)
        fun nameOf(reason: Exception): String = when (reason) {
            is MissingFieldException -> "it lacks ${reason.missingFields}"
            else -> reason::class.java.name
        }
    }
}
