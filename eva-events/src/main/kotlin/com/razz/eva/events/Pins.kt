package com.razz.eva.events

import com.razz.eva.domain.Pin
import com.razz.eva.domain.Pin.Mark
import com.razz.eva.domain.Pin.Mark.BREAKING
import com.razz.eva.domain.Pin.Mark.COMPATIBLE
import java.security.MessageDigest
import java.util.HexFormat

/** The shapes an event's JSON had, oldest first. A version is a place in this list, counted from 1. */
internal class Pins(private val pins: List<Pin>) {

    /** The oldest version that a reader of the current one understands. */
    val readsSince: Int = lastPlaceOf { it.mark == BREAKING }

    /** The current version. There is none without a pin. */
    fun version(): EventVersion {
        val readableSince = lastPlaceOf { it.mark != COMPATIBLE }
        return EventVersion(pins.size, pins.drop(readableSince - 1).map { it.hash })
    }

    /** The version with this pin, or `null` if this list does not have it. */
    fun versionOf(hash: String): Int? = pins.indexOfFirst { it.hash == hash }.takeIf { it >= 0 }?.plus(1)

    /** What to change so that the last pin says that the JSON looks like [shape], or `null` if it does. */
    fun objection(shape: String): String? {
        val last = pins.lastOrNull() ?: return "it has no pin yet, add ${pin(pins, COMPATIBLE, shape)}"
        val before = pins.dropLast(1)
        if (last.hash == hash(before, last.mark, shape)) return null
        val next = Mark.entries.joinToString(" or ") { mark -> pin(pins, mark, shape) }
        return """
            |its JSON is not what the last pin says.
            |    Never deployed: replace the last pin with ${pin(before, last.mark, shape)}
            |    Deployed: keep the event's name and append $next
            |    The event did not change: an earlier pin was edited or removed, or this format has other serializers
        """.trimMargin()
    }

    private fun lastPlaceOf(condition: (Pin) -> Boolean): Int = pins.indexOfLast(condition).coerceAtLeast(0) + 1

    private companion object {

        fun hash(before: List<Pin>, mark: Mark, shape: String): String {
            val history = before.joinToString("") { pin -> "${pin.hash} ${pin.mark}\n" }
            val digest = MessageDigest.getInstance("SHA-256").digest("$history$mark\n$shape".toByteArray())
            return HexFormat.of().formatHex(digest, 0, Int.SIZE_BYTES)
        }

        fun pin(before: List<Pin>, mark: Mark, shape: String): String {
            val marked = if (mark == COMPATIBLE) "" else ", $mark"
            return "Pin(\"${hash(before, mark, shape)}\"$marked)"
        }
    }
}
