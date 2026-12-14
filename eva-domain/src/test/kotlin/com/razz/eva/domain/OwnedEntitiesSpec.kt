package com.razz.eva.domain

import com.razz.eva.domain.DepartmentEvent.NameChanged
import com.razz.eva.domain.DepartmentEvent.OwnedDepartmentCreated
import com.razz.eva.domain.DepartmentId.Companion.randomDepartmentId
import com.razz.eva.domain.ModelState.NewState.Companion.newState
import com.razz.eva.domain.ModelState.PersistentState.Companion.persistentState
import com.razz.eva.domain.Ration.BUBALEH
import com.razz.eva.domain.Version.Companion.V1
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldStartWith

class OwnedEntitiesSpec : FunSpec({

    val deptId = randomDepartmentId()
    val boss = EmployeeId()
    fun badge(name: String, level: Int) = DeptBadge(deptId, name, level)
    fun stored() = persistentState<DepartmentId, DepartmentEvent>(V1, null)
    fun changed() = stored().raiseEvent(NameChanged(deptId, "Dept", "Dept v2"))
    fun created() = newState<DepartmentId, DepartmentEvent, OwnedDepartmentCreated>(
        OwnedDepartmentCreated(deptId, "Dept", boss, 1, BUBALEH),
    )
    fun dept(
        badges: OwnedEntities<DeptBadge, DeptBadge.Key>,
        state: ModelState<DepartmentId, DepartmentEvent>,
    ) = DeptAggregate(deptId, "Dept", boss, 1, BUBALEH, listOf<Employee>(), badges, state)

    test("plus adds under the entity's key, replaces an entity held under it, and minus removes it") {
        val gold = badge("gold", 1)
        val holder = OwnedEntities.none<DeptBadge, DeptBadge.Key>() + gold + badge("silver", 2)
        holder[gold.key()] shouldBe gold
        (gold.key() in holder) shouldBe true
        holder.size shouldBe 2
        val replaced = holder + badge("gold", 3)
        replaced[gold.key()] shouldBe badge("gold", 3)
        replaced.toList() shouldContainExactly listOf(badge("gold", 3), badge("silver", 2))
        val removed = replaced - gold.key()
        (gold.key() in removed) shouldBe false
        removed[gold.key()] shouldBe null
        removed.toList() shouldContainExactly listOf(badge("silver", 2))
        holder.toList() shouldContainExactly listOf(gold, badge("silver", 2))
    }

    test("two holders are equal when they hold equal entities, whatever they were loaded with") {
        val loaded = loadedOwnedEntities(badge("gold", 1))
        val fresh = OwnedEntities.none<DeptBadge, DeptBadge.Key>() + badge("gold", 1)
        loaded shouldBe fresh
        loaded.hashCode() shouldBe fresh.hashCode()
        loaded shouldNotBe fresh + badge("silver", 2)
        loaded shouldNotBe loadedOwnedEntities(badge("gold", 2))
    }

    test("a holder prints its entity class and its size, never its entities") {
        val holder = OwnedEntities.none<DeptBadge, DeptBadge.Key>() + badge("gold", 1) + badge("silver", 2)
        holder.toString() shouldBe "OwnedEntities(DeptBadge, size = 2)"
    }

    test("a loaded holder refuses two entities under one key") {
        shouldThrow<IllegalStateException> {
            loadedOwnedEntities(badge("gold", 1), badge("gold", 2))
        }.message shouldStartWith "Two DeptBadge entities were loaded under one key"
    }

    test("the changes delete a removed key, update a changed entity, insert a new key and leave an equal one") {
        val holder = loadedOwnedEntities(badge("gold", 1), badge("silver", 2), badge("bronze", 3))
        val changes = (holder - badge("gold", 1).key() + badge("silver", 5) + badge("bronze", 3) + badge("iron", 4))
            .changes()
        changes.deleted shouldContainExactly listOf(badge("gold", 1).key())
        changes.updated shouldContainExactly listOf(badge("silver", 5))
        changes.added shouldContainExactly listOf(badge("iron", 4))
    }

    test("a key removed and held again is one update, or nothing when the entity is equal") {
        val holder = loadedOwnedEntities(badge("gold", 1))
        val readded = holder - badge("gold", 1).key() + badge("gold", 2)
        readded.changes().run {
            deleted shouldBe listOf()
            updated shouldContainExactly listOf(badge("gold", 2))
            added shouldBe listOf()
        }
        val same = holder - badge("gold", 1).key() + badge("gold", 1)
        same.isChanged() shouldBe false
        same.changes().run {
            deleted shouldBe listOf()
            updated shouldBe listOf()
            added shouldBe listOf()
        }
    }

    test("a new aggregate's holder inserts everything it holds") {
        val holder = OwnedEntities.none<DeptBadge, DeptBadge.Key>() + badge("gold", 1) + badge("silver", 2)
        holder.changes().run {
            deleted shouldBe listOf()
            updated shouldBe listOf()
            added shouldContainExactlyInAnyOrder listOf(badge("gold", 1), badge("silver", 2))
        }
    }

    test("a written holder has nothing to change") {
        val holder = OwnedEntities.none<DeptBadge, DeptBadge.Key>() + badge("gold", 1)
        val rebased = holder.rebased()
        rebased.isLoaded shouldBe true
        rebased.isChanged() shouldBe false
        rebased shouldBe holder
        (loadedOwnedEntities(badge("gold", 1)) + badge("silver", 2)).rebased().isChanged() shouldBe false
    }

    test("a new aggregate refuses a loaded holder") {
        shouldThrow<IllegalStateException> {
            dept(loadedOwnedEntities(), created())
        }.message shouldStartWith "Aggregate [${deptId.stringValue()}] is new and holds DeptBadge entities loaded"
    }

    test("a stored aggregate refuses a holder its repository did not load, clean or changed") {
        shouldThrow<IllegalStateException> {
            dept(OwnedEntities.none(), stored())
        }.message shouldStartWith "Aggregate [${deptId.stringValue()}] is stored and holds DeptBadge entities its " +
            "repository did not load"
        shouldThrow<IllegalStateException> {
            dept(OwnedEntities.none<DeptBadge, DeptBadge.Key>() + badge("gold", 1), changed())
        }.message shouldStartWith "Aggregate [${deptId.stringValue()}] is stored and holds DeptBadge entities its " +
            "repository did not load"
    }

    test("a stored aggregate that raised no event refuses a changed holder, and names the event it lacks") {
        shouldThrow<IllegalStateException> {
            dept(loadedOwnedEntities(badge("gold", 1)) + badge("silver", 2), stored())
        }.message shouldBe "Aggregate [${deptId.stringValue()}] holds DeptBadge entities that differ from those it " +
            "was loaded with, and raised no event: raise one in the mutator that changes them"
        shouldThrow<IllegalStateException> {
            mutating { dept(loadedOwnedEntities(badge("gold", 1)), stored()).silentlyAward(badge("gold", 2)) }
        }
    }

    test("a changed aggregate accepts a changed holder, and a clean one a holder edited back to what it loaded") {
        val awarded = mutating { dept(loadedOwnedEntities(badge("gold", 1)), stored()).award(badge("silver", 2)) }
        awarded.badges.toList() shouldContainExactly listOf(badge("gold", 1), badge("silver", 2))
        awarded.isDirty() shouldBe true
        val gold = badge("gold", 1)
        dept(loadedOwnedEntities(gold) - gold.key() + gold, stored()).isPersisted() shouldBe true
    }

    test("an aggregate refuses an entity another aggregate owns") {
        val other = randomDepartmentId()
        shouldThrow<IllegalStateException> {
            dept(OwnedEntities.none<DeptBadge, DeptBadge.Key>() + DeptBadge(other, "gold", 1), created())
        }.message shouldBe "Aggregate [${deptId.stringValue()}] holds a DeptBadge entity owned by " +
            "[${other.stringValue()}]: an aggregate holds only the entities it owns"
        shouldThrow<IllegalStateException> {
            dept(loadedOwnedEntities(DeptBadge(other, "gold", 1)), stored())
        }
    }

    test("an aggregate refuses two holders of one entity class") {
        class TwoHolders : Aggregate<DepartmentId, DepartmentEvent>(
            deptId,
            stored(),
            listOf(),
            listOf(loadedOwnedEntities<DeptBadge, DeptBadge.Key>(), loadedOwnedEntities<DeptBadge, DeptBadge.Key>()),
        )
        shouldThrow<IllegalStateException> {
            TwoHolders()
        }.message shouldBe "Aggregate [${deptId.stringValue()}] holds two OwnedEntities of one entity class: hold " +
            "one per class"
    }
})
