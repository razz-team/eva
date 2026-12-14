@file:OptIn(TestDoubleApi::class)

package com.razz.eva.uow

import com.razz.eva.domain.DepartmentEvent.BadgeAwarded
import com.razz.eva.domain.DepartmentEvent.BadgeRevoked
import com.razz.eva.domain.DepartmentId.Companion.randomDepartmentId
import com.razz.eva.domain.DeptAggregate
import com.razz.eva.domain.DeptBadge
import com.razz.eva.domain.Employee
import com.razz.eva.domain.EmployeeId
import com.razz.eva.domain.ModelState.PersistentState.Companion.persistentState
import com.razz.eva.domain.Ration.BUBALEH
import com.razz.eva.domain.Tag
import com.razz.eva.domain.Version.Companion.V1
import com.razz.eva.domain.loadedOwnedEntities
import com.razz.eva.domain.mutating
import com.razz.eva.uow.Clocks.fixedUTC
import com.razz.eva.uow.Clocks.millisUTC
import com.razz.eva.uow.Holding.Companion.newHolding
import com.razz.eva.uow.composable.DummyUow
import com.razz.eva.uow.composable.UnitOfWork
import com.razz.eva.uow.verify.verifyInOrder
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.opentelemetry.api.OpenTelemetry
import java.util.UUID.randomUUID

class OwnedEntityChangesSpec : FunSpec({

    val executionContext = ExecutionContext(fixedUTC(millisUTC().instant()), OpenTelemetry.noop())
    fun stored(vararg badges: Pair<String, Int>): DeptAggregate<List<Employee>> {
        val id = randomDepartmentId()
        val held = loadedOwnedEntities(DeptBadge::class, badges.map { (name, level) -> DeptBadge(id, name, level) })
        return DeptAggregate(id, "Dept $id", EmployeeId(), 1, BUBALEH, listOf(), held, persistentState(V1, null))
    }
    fun badge(dept: DeptAggregate<*>, name: String, level: Int) = DeptBadge(dept.id(), name, level)
    fun key(dept: DeptAggregate<*>, name: String) = DeptBadge.Key(dept.id(), name)
    fun <R : Any> unit(block: suspend com.razz.eva.uow.composable.ChangesDsl.() -> R) =
        object : DummyUow<R>(executionContext) {
            override suspend fun tryPerform(principal: TestPrincipal, params: Params) = changes(block)
        }
    val owned = "DeptBadge is owned by an aggregate: change it through the aggregate"

    test("the aggregates' entity changes come first, every delete, then every update, then every insert") {
        val first = stored("gold" to 1, "silver" to 2)
        val second = stored("bronze" to 1, "iron" to 2)
        val tag = Tag(randomUUID(), "team", "core")
        val changes = unit {
            update(first) { revoke("silver").award(badge(first, "gold", 5)).award(badge(first, "jade", 4)) }
            update(second) { revoke("bronze").award(badge(second, "iron", 7)) }
            add(tag)
        }.tryPerform(TestPrincipal, DummyUow.Params)
        changes verifyInOrder {
            updates<DeptAggregate<*>> { id() shouldBe first.id() }
            updates<DeptAggregate<*>> { id() shouldBe second.id() }
            deletes<DeptBadge, DeptBadge.Key> { this shouldBe key(first, "silver") }
            deletes<DeptBadge, DeptBadge.Key> { this shouldBe key(second, "bronze") }
            updates<DeptBadge> { this shouldBe badge(first, "gold", 5) }
            updates<DeptBadge> { this shouldBe badge(second, "iron", 7) }
            adds<DeptBadge> { this shouldBe badge(first, "jade", 4) }
            adds<Tag> { this shouldBe tag }
            emitsEq(BadgeRevoked(first.id(), "silver"))
            emitsEq(BadgeAwarded(first.id(), "gold", 5))
            emitsEq(BadgeAwarded(first.id(), "jade", 4))
            emitsEq(BadgeRevoked(second.id(), "bronze"))
            emitsEq(BadgeAwarded(second.id(), "iron", 7))
        }
    }

    test("an aggregate another aggregate owns has its entity changes listed") {
        val dept = stored("gold" to 1)
        val awarded = mutating { dept.award(badge(dept, "silver", 2)) }
        val changes = ChangesAccumulator().apply { adding(newHolding(awarded)) }
            .withResult(Unit, null, PersistOrder.Registration)
        changes.entityChangesToPersist shouldContainExactly listOf(AddEntity(badge(dept, "silver", 2)))
    }

    test("a clean aggregate a block claims or a stub child hands back changes no entity") {
        val dept = stored("gold" to 1)
        val awarded = mutating { dept.award(badge(dept, "silver", 2)) }
        val claimed = unit { notChanged(dept) }.tryPerform(TestPrincipal, DummyUow.Params)
        claimed.entityChangesToPersist shouldBe listOf()
        val child = { ctx: ExecutionContext ->
            object : UnitOfWork<TestPrincipal, DummyUow.Params, DeptAggregate<List<Employee>>>(ctx) {
                override suspend fun tryPerform(principal: TestPrincipal, params: DummyUow.Params) =
                    stubChanges(awarded)
            }
        }
        val stubbed = unit { execute(child, TestPrincipal) { DummyUow.Params } }
            .tryPerform(TestPrincipal, DummyUow.Params)
        stubbed.entityChangesToPersist shouldBe listOf()
        val extended = unit {
            val handed = execute(child, TestPrincipal) { DummyUow.Params }
            update(handed)
        }.tryPerform(TestPrincipal, DummyUow.Params)
        extended.entityChangesToPersist shouldContainExactly listOf(AddEntity(badge(dept, "silver", 2)))
    }

    test("a block refuses to add, update or delete an owned entity on its own, and takes any other entity") {
        val dept = stored("gold" to 1)
        val gold = badge(dept, "gold", 1)
        shouldThrow<IllegalArgumentException> { unit { add(gold) }.tryPerform(TestPrincipal, DummyUow.Params) }
            .message shouldBe owned
        shouldThrow<IllegalArgumentException> { unit { update(gold) }.tryPerform(TestPrincipal, DummyUow.Params) }
            .message shouldBe owned
        shouldThrow<IllegalArgumentException> { unit { delete(gold) }.tryPerform(TestPrincipal, DummyUow.Params) }
            .message shouldBe owned
        shouldThrow<IllegalArgumentException> {
            unit { delete<DeptBadge, DeptBadge.Key>(gold.key()) }.tryPerform(TestPrincipal, DummyUow.Params)
        }.message shouldBe owned
        val tag = Tag(randomUUID(), "team", "core")
        val tags = unit {
            add(tag)
            update(tag.copy(value = "edge"))
            delete(tag)
            delete<Tag, Tag.Key>(Tag.Key(tag.subjectId, tag.name))
        }.tryPerform(TestPrincipal, DummyUow.Params)
        tags.entityChangesToPersist shouldContainExactly listOf(
            AddEntity(tag),
            UpdateEntity(tag.copy(value = "edge")),
            DeleteEntity(tag),
            DeleteEntityByKey(Tag.Key(tag.subjectId, tag.name), Tag::class),
        )
    }
})
