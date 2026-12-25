package com.razz.eva.events

import com.razz.eva.domain.Pin
import com.razz.eva.domain.Pin.Mark.BREAKING
import com.razz.eva.domain.Pin.Mark.COMPATIBLE
import com.razz.eva.domain.Pin.Mark.WIDENING
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

private const val ONE = """{"a":i64}"""
private const val TWO = """{"a":i64;"b"=:i64}"""
private const val THREE = """{"b"=:i64}"""

/** The hashes were computed outside of eva: they are in the source of every service, so they can never change. */
class PinsSpec : FunSpec({

    val history = listOf(
        Pin("5674ddc5"),
        Pin("b5fff04e"),
        Pin("30f613b6", WIDENING),
        // the shape of the version before it, with a new meaning
        Pin("5a8b3d66", BREAKING),
    )

    test("a list whose last pin has the current shape is fine at every version") {
        Pins(history.take(1)).objection(ONE) shouldBe null
        Pins(history.take(2)).objection(TWO) shouldBe null
        Pins(history.take(3)).objection(THREE) shouldBe null
        Pins(history).objection(THREE) shouldBe null
    }

    test("the first pin is printed ready to paste") {
        Pins(listOf()).objection(ONE) shouldBe """it has no pin yet, add Pin("5674ddc5")"""
    }

    test("a new shape gets a line for each thing it can mean") {
        Pins(history.take(2)).objection(THREE) shouldBe """
            |its JSON is not what the last pin says.
            |    Never deployed: replace the last pin with Pin("d1cd69c0")
            |    Deployed: keep the event's name and append Pin("ce6b9b8a") or Pin("30f613b6", WIDENING) or Pin("776cec45", BREAKING)
            |    The event did not change: an earlier pin was edited or removed, or this format has other serializers
        """.trimMargin()
    }

    test("a replaced pin keeps its mark") {
        Pins(history.take(3)).objection(ONE).shouldNotBeNull().lines()[1].trim().endsWith(", WIDENING)") shouldBe true
    }

    context("no edit of the list goes unnoticed") {
        mapOf(
            "the first pin is gone" to history.drop(1),
            "a pin in the middle is gone" to history - history[1],
            "an old pin has another hash" to listOf(Pin("5674ddc6")) + history.drop(1),
            "two pins are swapped" to listOf(history[1], history[0], history[2], history[3]),
            "an old mark is gone" to history.map { if (it === history[2]) Pin(it.hash) else it },
            "the last mark is gone" to history.dropLast(1) + Pin(history.last().hash),
            "the last mark is another one" to history.dropLast(1) + Pin(history.last().hash, WIDENING),
            "another branch put its pin in between" to history.take(1) + Pin("ce6b9b8a") + history.drop(1),
        ).forEach { (edit, pins) ->
            test(edit) {
                Pins(pins).objection(THREE).shouldNotBeNull()
            }
        }
    }

    test("the marks say who reads whom") {
        fun versions(vararg marks: Pin.Mark) =
            Pins(marks.mapIndexed { index, mark -> Pin("${index + 1}", mark) })
                .let { it.version().toString() to it.readsSince }

        versions(COMPATIBLE) shouldBe ("1 1" to 1)
        versions(COMPATIBLE, COMPATIBLE, COMPATIBLE) shouldBe ("3 1 2 3" to 1)
        versions(COMPATIBLE, WIDENING, COMPATIBLE) shouldBe ("3 2 3" to 1)
        versions(COMPATIBLE, WIDENING, BREAKING, COMPATIBLE) shouldBe ("4 3 4" to 3)
        versions(COMPATIBLE, BREAKING, WIDENING, COMPATIBLE) shouldBe ("4 3 4" to 2)
    }

    test("a pin is found at its version, and a pin of another list is not") {
        Pins(history).versionOf("5674ddc5") shouldBe 1
        Pins(history).versionOf("5a8b3d66") shouldBe 4
        Pins(history).versionOf("ce6b9b8a") shouldBe null
    }
})
