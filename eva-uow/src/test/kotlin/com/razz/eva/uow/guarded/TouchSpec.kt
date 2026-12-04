package com.razz.eva.uow.guarded

import com.razz.eva.domain.Department
import com.razz.eva.domain.Department.Companion.newDepartment
import com.razz.eva.domain.Department.OrphanedDepartment
import com.razz.eva.domain.Department.OwnedDepartment
import com.razz.eva.domain.DepartmentId.Companion.randomDepartmentId
import com.razz.eva.domain.DeptAggregate
import com.razz.eva.domain.Employee
import com.razz.eva.domain.EmployeeId.Companion.randomEmployeeId
import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelState.PersistentState.Companion.persistentState
import com.razz.eva.domain.Ration.BUBALEH
import com.razz.eva.domain.Version.Companion.V1
import com.razz.eva.domain.Version.Companion.version
import com.razz.eva.domain.mutating
import com.razz.eva.uow.AddModel
import com.razz.eva.uow.ChangesAccumulator
import com.razz.eva.uow.Clocks.fixedUTC
import com.razz.eva.uow.Clocks.millisUTC
import com.razz.eva.uow.ExecutionContext
import com.razz.eva.uow.NoopModel
import com.razz.eva.uow.PersistOrder
import com.razz.eva.uow.TestPrincipal
import com.razz.eva.uow.TouchModel
import com.razz.eva.uow.UpdateModel
import com.razz.eva.uow.firstAttempt
import com.razz.eva.uow.guarded.Fixtures.department
import com.razz.eva.uow.guarded.Fixtures.employee
import com.razz.eva.uow.guarded.Fixtures.proof
import com.razz.eva.uow.guarded.Proven.Companion.proven
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.opentelemetry.api.OpenTelemetry
import kotlin.reflect.KClass

/** A touch registers a read model whose write moves only its version, and how it meets other registrations of it. */
class TouchSpec : FunSpec({

    val noAttempt = ExecutionContext(fixedUTC(millisUTC().instant()), OpenTelemetry.noop())
    val away = department("Away")
    fun at(version: Long, e: Employee) =
        Employee(e.id(), e.name, e.departmentId, e.email, e.ration, persistentState(version(version), null))
    fun owning(vararg employees: Employee) = DeptAggregate(
        randomDepartmentId(), "Owner", randomEmployeeId(), 1, BUBALEH, employees.toList(), persistentState(V1, null),
    )
    // the accumulator a later block starts from, inheriting what [earlier] registered
    fun after(earlier: ChangesAccumulator.() -> Unit): ChangesAccumulator {
        val first = ChangesAccumulator()
        first.earlier()
        first.withResult(Unit, null, PersistOrder.Registration)
        return ChangesAccumulator.seededFrom(first.handOff(), "Later")
    }
    // a chain's first unit, started as the executor starts it: from an empty block's hand-off
    fun firstUnit(name: String) = ChangesAccumulator.seededFrom(ChangesAccumulator().handOffToNextUnit(mapOf()), name)
    // the accumulator the next unit of a chain starts from, after a unit that registered what [earlier] does
    fun nextUnit(earlier: ChangesAccumulator.() -> Unit): ChangesAccumulator {
        val first = firstUnit("First")
        first.earlier()
        first.withResult(Unit, null, PersistOrder.Registration)
        return ChangesAccumulator.seededFrom(first.handOffToNextUnit(mapOf()), "Later")
    }
    val once = "Change for a given model [%s] was already registered"
    fun registeredTwice(model: Model<*, *>) = once.format(model.id().stringValue())

    context("before a touch") {
        test("nothing: the touch registers the model as touched, with no events") {
            val x = employee()
            val changes = ChangesAccumulator().apply { touching(x) }
            val change = changes.modelChangesToPersist.single().shouldBeInstanceOf<TouchModel<*, *>>()
            change.model shouldBeSameInstanceAs x
            change.modelEvents shouldBe listOf()
        }
        test("a changed or a new model is refused, since a touch would drop its write") {
            val changed = employee().mutating { changeDepartment(away) }
            shouldThrow<IllegalArgumentException> { ChangesAccumulator().touching(changed) }.message shouldBe
                "Attempted to touch changed model [${changed.id().stringValue()}]. A touch writes only the " +
                "version, so the model's write would be dropped. Register a new model with add and a changed one " +
                "with update"
            val created = newDepartment("Fresh", randomEmployeeId(), 1, BUBALEH)
            shouldThrow<IllegalArgumentException> { ChangesAccumulator().touching(created) }.message shouldStartWith
                "Attempted to touch new model"
        }
        test("notChanged in the same block: refused, a model is registered once") {
            val x = employee()
            val changes = ChangesAccumulator().apply { claimingUnchanged(x) }
            shouldThrow<IllegalStateException> { changes.touching(x) }.message shouldStartWith registeredTwice(x)
        }
        test("notChanged in an earlier block: the claim becomes the touch") {
            val x = employee()
            val later = after { claimingUnchanged(x) }
            later.touching(x)
            later.modelChangesToPersist.single().shouldBeInstanceOf<TouchModel<*, *>>().model shouldBeSameInstanceAs x
        }
        test("an update or an add in the same block: refused") {
            val x = employee()
            val moved = x.mutating { changeDepartment(away) }
            val updated = ChangesAccumulator().apply { updating(moved) }
            shouldThrow<IllegalStateException> { updated.touching(x) }.message shouldStartWith registeredTwice(x)
        }
        test("an update or an add in an earlier block: kept, since the update checks its version already") {
            val x = employee()
            val moved = x.mutating { changeDepartment(away) }
            val later = after { updating(moved) }
            later.touching(x)
            later.modelChangesToPersist.single().shouldBeInstanceOf<UpdateModel<*, *>>().model shouldBeSameInstanceAs
                moved
            val created = newDepartment("Fresh", randomEmployeeId(), 1, BUBALEH)
            val afterAdd = after { adding(created) }
            val stored = OwnedDepartment(
                created.id(), "Fresh", checkNotNull(created.boss), 1, BUBALEH, persistentState(V1, null),
            )
            afterAdd.touching(stored)
            afterAdd.modelChangesToPersist.single().shouldBeInstanceOf<AddModel<*, *>>().model shouldBeSameInstanceAs
                created
        }
        test("a touch in the same block: refused") {
            val x = employee()
            val touched = ChangesAccumulator().apply { touching(x) }
            shouldThrow<IllegalStateException> { touched.touching(x) }.message shouldStartWith registeredTwice(x)
        }
        test("a touch in an earlier block: kept") {
            val x = employee()
            val later = after { touching(x) }
            later.touching(at(1, x))
            later.modelChangesToPersist.single().shouldBeInstanceOf<TouchModel<*, *>>().model shouldBeSameInstanceAs x
        }
    }

    context("after a touch") {
        test("an update in the same block: refused") {
            val x = employee()
            val touched = ChangesAccumulator().apply { touching(x) }
            shouldThrow<IllegalStateException> { touched.updating(x.mutating { changeDepartment(away) }) }
                .message shouldStartWith registeredTwice(x)
        }
        test("an update in a later block: replaces the touch") {
            val x = employee()
            val moved = x.mutating { changeDepartment(away) }
            val later = after { touching(x) }
            later.updating(moved)
            later.modelChangesToPersist.single().shouldBeInstanceOf<UpdateModel<*, *>>().model shouldBeSameInstanceAs
                moved
        }
        test("notChanged in the same block: refused") {
            val x = employee()
            val touched = ChangesAccumulator().apply { touching(x) }
            shouldThrow<IllegalStateException> { touched.claimingUnchanged(x) }.message shouldStartWith
                registeredTwice(x)
        }
        test("notChanged in a later block: keeps the touch") {
            val x = employee()
            val later = after { touching(x) }
            later.claimingUnchanged(x)
            later.modelChangesToPersist.single().shouldBeInstanceOf<TouchModel<*, *>>()
        }
        test("update(model) { this }, in the same block or a later one: covered, nothing changes") {
            val x = employee()
            val touched = ChangesAccumulator().apply { touching(x) }
            touched.declining(x)
            touched.modelChangesToPersist.single().shouldBeInstanceOf<TouchModel<*, *>>()
            val later = after { touching(x) }
            later.declining(x)
            later.modelChangesToPersist.single().shouldBeInstanceOf<TouchModel<*, *>>()
        }
        test("an aggregate in the same block that owns a later state at the touched version replaces the touch") {
            val x = employee()
            val moved = x.mutating { changeDepartment(away) }
            val changes = ChangesAccumulator().apply {
                touching(x)
                updating(owning(moved).rename("Renamed"))
            }
            changes.modelChangesToPersist.single { it.id == x.id() }.shouldBeInstanceOf<UpdateModel<*, *>>()
                .model shouldBeSameInstanceAs moved
        }
        test("an aggregate in the same block that owns a later state at another version is refused") {
            val x = employee()
            val owner = owning(at(2, x).mutating { changeDepartment(away) }).rename("Renamed")
            val changes = ChangesAccumulator().apply {
                touching(x)
                updating(owner)
            }
            shouldThrow<IllegalStateException> { changes.modelChangesToPersist }.message shouldBe
                "Aggregate [${owner.id().stringValue()}] owns model [${x.id().stringValue()}] at version 2, and " +
                "the block touched it at version 1: one of them was read again. Put the touched instance into the " +
                "aggregate"
        }
        test("an aggregate in a later block that owns a later state at another version replaces the touch") {
            val x = employee()
            val moved = at(2, x).mutating { changeDepartment(away) }
            val later = after { touching(x) }
            later.updating(owning(moved).rename("Renamed"))
            later.modelChangesToPersist.single { it.id == x.id() }.model shouldBeSameInstanceAs moved
        }
        test("an aggregate that owns a clean instance at another version leaves the touch in place") {
            val x = employee()
            val changes = ChangesAccumulator().apply {
                touching(x)
                updating(owning(at(2, x)).rename("Renamed"))
            }
            changes.modelChangesToPersist.single { it.id == x.id() }.shouldBeInstanceOf<TouchModel<*, *>>()
                .model shouldBeSameInstanceAs x
        }
    }

    context("in a guarded block") {
        fun block(
            unguarded: Set<KClass<out Model<*, *>>>,
            body: suspend GuardedChangesDsl<TestProof<*>>.(EmployeeParams) -> Model<*, *>,
        ) = { ctx: ExecutionContext ->
            object : GuardedUnitOfWork<TestPrincipal, TestProof<*>, EmployeeParams, Model<*, *>>(
                ctx, Configuration.default(), EmployeesGuarded, unguarded,
            ) {
                override fun name() = "Touching"
                override suspend fun tryPerform(principal: TestPrincipal, params: EmployeeParams) =
                    changes { body(params) }
            }
        }
        val x = employee()

        test("touches a model read with model(), which counts as written") {
            val changes = block(setOf()) { touch(it.employee.model()) }
                .firstAttempt(noAttempt, TestPrincipal) { EmployeeParams(proven(proof(x)) { x }) }
            changes.modelChangesToPersist.single().shouldBeInstanceOf<TouchModel<*, *>>().model shouldBeSameInstanceAs x
        }
        test("refuses to touch a guarded model the block did not read with model()") {
            val other = employee()
            shouldThrow<IllegalStateException> {
                block(setOf()) { p ->
                    notChanged(p.employee.model())
                    touch(other)
                }.firstAttempt(noAttempt, TestPrincipal) { EmployeeParams(proven(proof(x)) { x }) }
            }.message shouldBe "Touching may not update ${other.id().stringValue()}: the block did not read it " +
                "from a Proven with model(), and Employee is not in unguardedWrites. Read it with params.x.model()"
        }
        test("refuses to touch a model at another version than model() returned") {
            shouldThrow<IllegalStateException> {
                block(setOf()) { p ->
                    p.employee.model()
                    touch(at(2, x))
                }.firstAttempt(noAttempt, TestPrincipal) { EmployeeParams(proven(proof(x)) { x }) }
            }.message shouldBe "Touching registers ${x.id().stringValue()} at version 2, and model() returned it " +
                "at version 1. Change the model that model() returned"
        }
        test("touches a model of a type in unguardedWrites without a read") {
            val dept: Department<*> = department("Kept")
            val changes = block(setOf(Department::class)) { p ->
                notChanged(p.employee.model())
                touch(dept)
            }.firstAttempt(noAttempt, TestPrincipal) { EmployeeParams(proven(proof(x)) { x }) }
            changes.modelChangesToPersist.map { it::class } shouldBe listOf(NoopModel::class, TouchModel::class)
        }
        test("refuses to touch an aggregate that owns a changed guarded model the block did not read") {
            val owner = owning(employee().mutating { changeDepartment(away) })
            shouldThrow<IllegalStateException> {
                block(setOf(DeptAggregate::class)) { p ->
                    notChanged(p.employee.model())
                    touch(owner)
                }.firstAttempt(noAttempt, TestPrincipal) { EmployeeParams(proven(proof(x)) { x }) }
            }.message shouldStartWith "Touching registers ${owner.id().stringValue()}, which owns the changed model"
        }
    }

    context("the version a chain must write each model at: the one an earlier unit decided it on") {
        test("a later block that updates a touched model at another version holds a change at another version") {
            val x = employee()
            val later = nextUnit { touching(x) }
            later.updating(at(2, x).mutating { changeDepartment(away) })
            later.changesAtAnotherVersion().single().id shouldBe x.id()
        }
        test("the same at the touched version holds none") {
            val x = employee()
            val later = nextUnit { touching(x) }
            later.updating(x.mutating { changeDepartment(away) })
            later.changesAtAnotherVersion() shouldBe listOf()
        }
        test("a third block that extends the change again keeps the first version") {
            val dept = department("Touched")
            val second = nextUnit { touching(dept) }
            val reread = OrphanedDepartment(
                dept.id(), dept.name, dept.headcount, dept.ration, persistentState(version(2), null),
            )
            second.updating(reread.mutating { rename("Second") })
            second.withResult(Unit, null, PersistOrder.Registration)
            val third = ChangesAccumulator.seededFrom(second.handOffToNextUnit(mapOf()), "Third")
            val held = third.changeFor(dept.id())?.model as OrphanedDepartment
            third.updating(held.mutating { rename("Third") })
            third.changesAtAnotherVersion().single().model.shouldBeInstanceOf<OrphanedDepartment>().name shouldBe
                "Third"
        }
        test("a model an earlier block's aggregate owns counts from its first registration too") {
            val x = employee()
            val later = nextUnit { claimingUnchanged(owning(x)) }
            later.updating(at(2, x).mutating { changeDepartment(away) })
            later.changesAtAnotherVersion().single().id shouldBe x.id()
        }
        test("a composed child's first registration reaches its parent through the merge") {
            val x = employee()
            val parent = firstUnit("Parent")
            val child = ChangesAccumulator.seededFrom(parent.handOff(), "Child")
            child.touching(x)
            parent.merging("Child", child.withResult(Unit, null, PersistOrder.Registration))
            parent.withResult(Unit, null, PersistOrder.Registration)
            val later = ChangesAccumulator.seededFrom(parent.handOffToNextUnit(mapOf()), "Later")
            later.updating(at(2, x).mutating { changeDepartment(away) })
            later.changesAtAnotherVersion().single().id shouldBe x.id()
        }
        test("an owned model a composed child saw, or its parent saw before the child, reaches the next unit") {
            val x = employee()
            val y = employee()
            val parentSaw = firstUnit("ParentSaw")
            parentSaw.claimingUnchanged(owning(x))
            val child = ChangesAccumulator.seededFrom(parentSaw.handOff(), "Child")
            child.touching(y)
            parentSaw.merging("Child", child.withResult(Unit, null, PersistOrder.Registration))
            val childSaw = firstUnit("ChildSaw")
            val seeing = ChangesAccumulator.seededFrom(childSaw.handOff(), "Child")
            seeing.claimingUnchanged(owning(x))
            childSaw.merging("Child", seeing.withResult(Unit, null, PersistOrder.Registration))
            for (unit in listOf(parentSaw, childSaw)) {
                unit.withResult(Unit, null, PersistOrder.Registration)
                val later = ChangesAccumulator.seededFrom(unit.handOffToNextUnit(mapOf()), "Later")
                later.updating(at(2, x).mutating { changeDepartment(away) })
                later.changesAtAnotherVersion().single().id shouldBe x.id()
            }
        }
        test("an inherited aggregate that takes in an older read checks the models it owns too") {
            val x = employee()
            val owner = owning(at(2, x))
            val later = nextUnit { claimingUnchanged(owner) }
            later.claimingUnchanged(DeptAggregate(
                owner.id(), owner.name, randomEmployeeId(), 1, BUBALEH, listOf(x), persistentState(V1, null),
            ))
            later.withResult(Unit, null, PersistOrder.Registration)
            later.changesAtAnotherVersion().single().id shouldBe owner.id()
        }
        test("one unit's own registrations are compared with no other: a unit alone writes what execute writes") {
            val x = employee()
            val unit = ChangesAccumulator.seededFrom(ChangesAccumulator().handOffToNextUnit(mapOf()), "Unit")
            unit.claimingUnchanged(owning(x))
            unit.updating(at(2, x).mutating { changeDepartment(away) })
            unit.changesAtAnotherVersion() shouldBe listOf()
            unit.withResult(Unit, null, PersistOrder.Registration)
            val later = ChangesAccumulator.seededFrom(unit.handOffToNextUnit(mapOf()), "Later")
            later.changesAtAnotherVersion() shouldBe listOf()
        }
        test("a later unit that sees a model at another version, and writes no change for it, keeps the earlier") {
            val x = employee()
            val second = nextUnit { claimingUnchanged(owning(x)) }
            second.claimingUnchanged(owning(at(2, x)))
            second.changesAtAnotherVersion() shouldBe listOf()
            second.withResult(Unit, null, PersistOrder.Registration)
            val third = ChangesAccumulator.seededFrom(second.handOffToNextUnit(mapOf()), "Third")
            third.updating(at(2, x).mutating { changeDepartment(away) })
            third.changesAtAnotherVersion().single().id shouldBe x.id()
        }
        test("a block no chain started records no versions: the unit after it is compared with none") {
            val x = employee()
            val y = employee()
            val plain = ChangesAccumulator()
            plain.touching(x)
            plain.claimingUnchanged(owning(y))
            plain.withResult(Unit, null, PersistOrder.Registration)
            val later = ChangesAccumulator.seededFrom(plain.handOffToNextUnit(mapOf()), "Later")
            later.updating(at(2, x).mutating { changeDepartment(away) })
            later.updating(at(2, y).mutating { changeDepartment(away) })
            later.changesAtAnotherVersion() shouldBe listOf()
        }
        test("a unit that saw a model at two versions decided on the first") {
            val x = employee()
            val later = nextUnit {
                claimingUnchanged(owning(x))
                claimingUnchanged(owning(at(2, x)))
            }
            later.updating(at(2, x).mutating { changeDepartment(away) })
            later.changesAtAnotherVersion().single().id shouldBe x.id()
        }
        test("an inherited change that takes in an older read holds a change at another version") {
            val x = employee()
            val newer = at(2, x)
            listOf<ChangesAccumulator.() -> Unit>(
                { touching(x) },
                { claimingUnchanged(x) },
                { declining(x) },
            ).forEach { takesIn ->
                val later = nextUnit { touching(newer) }
                later.takesIn()
                later.modelChangesToPersist.single().model shouldBeSameInstanceAs newer
                later.changesAtAnotherVersion().single().id shouldBe x.id()
            }
            val later = nextUnit { touching(newer) }
            later.reading(x)
            later.changesAtAnotherVersion().single().id shouldBe x.id()
        }
        test("the conflict reaches a composed child, comes back through its merge, and reaches the next unit") {
            val x = employee()
            val y = employee()
            val later = nextUnit { touching(at(2, x)) }
            val child = ChangesAccumulator.seededFrom(later.handOff(), "Child")
            child.claimingUnchanged(x)
            later.merging("Child", child.withResult(Unit, null, PersistOrder.Registration))
            later.changesAtAnotherVersion().single().id shouldBe x.id()
            val other = ChangesAccumulator.seededFrom(later.handOff(), "Other")
            other.touching(y)
            later.merging("Other", other.withResult(Unit, null, PersistOrder.Registration))
            later.changesAtAnotherVersion().single().id shouldBe x.id()
            later.withResult(Unit, null, PersistOrder.Registration)
            val next = ChangesAccumulator.seededFrom(later.handOffToNextUnit(mapOf()), "Next")
            next.changesAtAnotherVersion().single().id shouldBe x.id()
        }
    }
})
