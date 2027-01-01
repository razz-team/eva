package com.razz.eva.events

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class EventVersionSpec : FunSpec({

    test("a version is stored as its number and the pins of all versions whose readers understand it") {
        val version = EventVersion(number = 3, pins = listOf("981966e0", "70e19cbd"))

        version.toString() shouldBe "3 981966e0 70e19cbd"
        version.readableSince shouldBe 2
        EventVersion.parse("3 981966e0 70e19cbd") shouldBe version
        EventVersion.parse("1 593fab62").readableSince shouldBe 1
    }

    test("anything else in the column is refused") {
        listOf("", "3", "x 981966e0", "981966e0", "1 981966e0 70e19cbd", "0 981966e0").forEach { text ->
            shouldThrow<IllegalArgumentException> { EventVersion.parse(text) }
        }
    }
})
