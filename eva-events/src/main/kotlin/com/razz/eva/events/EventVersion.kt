package com.razz.eva.events

/**
 * The version of a published event's JSON: its [number], and the [pins] of all the versions whose readers understand
 * it, its own last. The `event_version` column of `model_events` has it as [toString] writes it.
 */
data class EventVersion(val number: Int, val pins: List<String>) {

    init {
        require(pins.size in 1..number) { "Version $number cannot have ${pins.size} pins" }
    }

    /** The oldest version whose readers understand it. */
    val readableSince: Int = number - pins.size + 1

    override fun toString(): String = "$number ${pins.joinToString(" ")}"

    companion object {

        /** The version that an `event_version` column has. */
        fun parse(text: String): EventVersion {
            val parts = text.split(" ")
            val number = requireNotNull(parts.first().toIntOrNull()) { "\"$text\" is not the version of an event" }
            return EventVersion(number, parts.drop(1))
        }
    }
}
