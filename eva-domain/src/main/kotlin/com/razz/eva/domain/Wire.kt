package com.razz.eva.domain

import com.razz.eva.domain.Pin.Mark
import com.razz.eva.domain.Pin.Mark.COMPATIBLE
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.MetaSerializable

/**
 * Makes the class of a [VersionedEvent] serializable and says how its JSON looked in every version: [pins] has one pin
 * for each shape, oldest first, so their number is the event's version. Leave the pins out of a new event and build
 * `Persisting`: the check it runs prints the pin to add.
 *
 * [model] is the event's `modelName`, which a reader needs and cannot get from the class.
 */
@OptIn(ExperimentalSerializationApi::class)
@MetaSerializable
@Target(AnnotationTarget.CLASS)
annotation class Wire(val model: String, vararg val pins: Pin)

/**
 * One shape of a versioned event's JSON. Its [hash] covers the shape, the [mark] and all the pins before it, so nobody
 * can edit or remove a published pin unnoticed.
 */
@Target()
annotation class Pin(val hash: String, val mark: Mark = COMPATIBLE) {

    /** What a new shape means for the versions before it. */
    enum class Mark {

        /** Each version reads the other: only fields with a default were added. */
        COMPATIBLE,

        /** Older readers cannot read it, and it reads all that is older: a field was removed or an enum value added. */
        WIDENING,

        /** Neither version reads the other: a type or a meaning changed. */
        BREAKING,
    }
}
