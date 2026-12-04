package com.razz.eva.uow.guarded

import com.razz.eva.domain.Department
import com.razz.eva.domain.DepartmentId.Companion.randomDepartmentId
import com.razz.eva.domain.DeptAggregate
import com.razz.eva.domain.Employee
import com.razz.eva.domain.EmployeeEvent.EmployeeCreated
import com.razz.eva.domain.EmployeeId.Companion.randomEmployeeId
import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelId
import com.razz.eva.domain.ModelState.NewState.Companion.newState
import com.razz.eva.domain.ModelState.PersistentState.Companion.persistentState
import com.razz.eva.domain.Ration.BUBALEH
import com.razz.eva.domain.Version.Companion.V1
import com.razz.eva.domain.mutating
import com.razz.eva.uow.AddModel
import com.razz.eva.uow.Changes
import com.razz.eva.uow.ChangesAccumulator
import com.razz.eva.uow.Clocks.fixedUTC
import com.razz.eva.uow.Clocks.millisUTC
import com.razz.eva.uow.ExecutionContext
import com.razz.eva.uow.InstantiationContext
import com.razz.eva.uow.NoopModel
import com.razz.eva.uow.PersistOrder
import com.razz.eva.uow.TestPrincipal
import com.razz.eva.uow.UpdateModel
import com.razz.eva.uow.composable.ChangesDsl
import com.razz.eva.uow.composable.UnitOfWork
import com.razz.eva.uow.guarded.Fixtures.department
import com.razz.eva.uow.guarded.Fixtures.employee
import com.razz.eva.uow.guarded.Fixtures.proof
import com.razz.eva.uow.guarded.Proven.Companion.proven
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.opentelemetry.api.OpenTelemetry
import kotlin.reflect.KClass

/**
 * The units of a chain, each started from the changes of the one before as the executor starts them: a guarded model an
 * earlier unit changed is locked, for the later unit and for every child it composes.
 */
class ChainLocksSpec : FunSpec({

    val clock = fixedUTC(millisUTC().instant())
    val away = department("Away")
    val other = department("Other")
    val aggregates: Set<KClass<out Model<*, *>>> = setOf(DeptAggregate::class)

    // what the executor locks before the next unit: the guarded models the changes so far add or update
    fun locksOf(seed: Changes<*>): Map<ModelId<out Comparable<*>>, Model<*, *>> = seed.modelChangesToPersist
        .filter { (it is AddModel<*, *> || it is UpdateModel<*, *>) && EmployeesGuarded.canBeGuarded(it.model::class) }
        .associate { it.id to it.model }

    // [name] is empty for the later units, so a refusal names who made it: the guarded block says "A guarded unit of
    // work", the accumulator under it "A unit of work"
    suspend fun step(
        run: InstantiationContext.Run,
        seed: Changes<*>?,
        employee: Employee?,
        unguarded: Set<KClass<out Model<*, *>>> = setOf(),
        name: String = "",
        body: suspend GuardedChangesDsl<TestProof<*>>.(StepParams) -> Any,
    ): Changes<*> {
        val attempt = InstantiationContext.External(0, TestPrincipal, run)
        val context = ExecutionContext(
            clock,
            OpenTelemetry.noop(),
            inheritedChanges = seed?.let { checkNotNull(it.accumulator).handOffToNextUnit(locksOf(it)) },
            attempt = attempt,
        )
        val unit = object : GuardedUnitOfWork<TestPrincipal, TestProof<*>, StepParams, Any>(
            context, Configuration.default(), EmployeesGuarded, unguarded,
        ) {
            override fun name() = name
            override suspend fun tryPerform(principal: TestPrincipal, params: StepParams) = changes { body(params) }
        }
        return unit.tryPerform(TestPrincipal, StepParams(employee?.let { attempt.proven(proof(it)) { it } }))
    }
    suspend fun moves(run: InstantiationContext.Run, x: Employee) =
        step(run, null, x, name = "Moves") { p -> update(checkNotNull(p.employee).model()) { changeDepartment(away) } }
    fun child(body: suspend ChangesDsl.() -> Any) = { ctx: ExecutionContext ->
        object : UnitOfWork<TestPrincipal, ChildParams, Any>(ctx) {
            override fun name() = "Child"
            override suspend fun tryPerform(principal: TestPrincipal, params: ChildParams) = changes { body() }
        }
    }
    fun owning(vararg employees: Employee) = DeptAggregate(
        randomDepartmentId(), "Owner", randomEmployeeId(), 1, BUBALEH, employees.toList(), persistentState(V1, null),
    ).rename("Renamed")
    fun refusedBy(who: String, x: Employee) = "$who may not read or register ${x.id().stringValue()}: an earlier " +
        "unit of this chain changed it. A chain decides and writes each guarded model in one unit: write it in the " +
        "unit that changed it"
    val block = "A guarded unit of work"
    val accumulator = "A unit of work"

    context("a later unit's guarded block refuses a model an earlier unit changed, before its other checks") {
        test("model()") {
            val run = InstantiationContext.Run()
            val x = employee()
            val first = moves(run, x)
            shouldThrow<ChainOverlapException> { step(run, first, x) { p -> checkNotNull(p.employee).model() } }
                .message shouldBe refusedBy(block, x)
        }
        test("update and update { }, of the instance the earlier unit wrote and of the model read again") {
            val run = InstantiationContext.Run()
            val x = employee()
            val first = moves(run, x)
            val held = first.modelChangesToPersist.single().model as Employee
            shouldThrow<ChainOverlapException> {
                step(run, first, null) { update(x.mutating { changeDepartment(other) }) }
            }.message shouldBe refusedBy(block, x)
            shouldThrow<ChainOverlapException> { step(run, first, null) { update(x) { changeDepartment(other) } } }
                .message shouldBe refusedBy(block, x)
            shouldThrow<ChainOverlapException> { step(run, first, null) { update(held) { changeDepartment(other) } } }
                .message shouldBe refusedBy(block, x)
        }
        test("notChanged and touch") {
            val run = InstantiationContext.Run()
            val x = employee()
            val first = moves(run, x)
            shouldThrow<ChainOverlapException> { step(run, first, null) { notChanged(x) } }
                .message shouldBe refusedBy(block, x)
            shouldThrow<ChainOverlapException> { step(run, first, null) { touch(x) } }
                .message shouldBe refusedBy(block, x)
        }
        test("an aggregate that owns a changed or a clean instance of it") {
            val run = InstantiationContext.Run()
            val x = employee()
            val first = moves(run, x)
            shouldThrow<ChainOverlapException> {
                step(run, first, null, aggregates) { update(owning(x.mutating { changeDepartment(other) })) }
            }.message shouldBe refusedBy(block, x)
            shouldThrow<ChainOverlapException> { step(run, first, null, aggregates) { update(owning(x)) } }
                .message shouldBe refusedBy(block, x)
            shouldThrow<ChainOverlapException> { step(run, first, null, aggregates) { add(owning(x)) } }
                .message shouldBe refusedBy(block, x)
        }
    }

    context("the accumulator under the block refuses it too") {
        test("an add of its id") {
            val run = InstantiationContext.Run()
            val x = employee()
            val first = moves(run, x)
            val sameId = Employee(
                x.id(), x.name, x.departmentId, x.email, x.ration,
                newState(EmployeeCreated(x.id(), x.name, x.departmentId, x.email, x.ration)),
            )
            shouldThrow<ChainOverlapException> { step(run, first, null) { add(sameId) } }
                .message shouldBe refusedBy(accumulator, x)
        }
        test("a composed child's notChanged and update, of the model read again and of the instance held") {
            val run = InstantiationContext.Run()
            val x = employee()
            val first = moves(run, x)
            val held = first.modelChangesToPersist.single().model as Employee
            for (kept in listOf(x, held)) {
                shouldThrow<ChainOverlapException> {
                    step(run, first, null) { execute(child { notChanged(kept) }, TestPrincipal) { ChildParams } }
                }.message shouldBe refusedBy("Child", x)
            }
            shouldThrow<ChainOverlapException> {
                step(run, first, null) {
                    execute(child { update(x.mutating { changeDepartment(other) }) }, TestPrincipal) { ChildParams }
                }
            }.message shouldBe refusedBy("Child", x)
            shouldThrow<ChainOverlapException> {
                step(run, first, null) {
                    execute(child { update(held) { changeDepartment(other) } }, TestPrincipal) { ChildParams }
                }
            }.message shouldBe refusedBy("Child", x)
        }
        test("an aggregate a composed child registers, owning a clean instance read again") {
            val run = InstantiationContext.Run()
            val x = employee()
            val first = moves(run, x)
            shouldThrow<ChainOverlapException> {
                step(run, first, null) { execute(child { update(owning(x)) }, TestPrincipal) { ChildParams } }
            }.message shouldBe refusedBy("Child", x)
        }
        test("each registration a block can make") {
            val x = employee()
            val held = x.mutating { changeDepartment(away) }
            fun later(): ChangesAccumulator {
                val first = ChangesAccumulator().apply { updating(held) }
                first.withResult(Unit, null, PersistOrder.Registration)
                return ChangesAccumulator.seededFrom(first.handOffToNextUnit(mapOf(x.id() to held)), "Later")
            }
            val refusal = refusedBy("Later", x)
            shouldThrow<ChainOverlapException> { later().updating(held.mutating { changeDepartment(other) }) }
                .message shouldBe refusal
            shouldThrow<ChainOverlapException> { later().claimingUnchanged(x) }.message shouldBe refusal
            shouldThrow<ChainOverlapException> { later().declining(held) }.message shouldBe refusal
            shouldThrow<ChainOverlapException> { later().touching(x) }.message shouldBe refusal
            val sameId = Employee(
                x.id(), x.name, x.departmentId, x.email, x.ration,
                newState(EmployeeCreated(x.id(), x.name, x.departmentId, x.email, x.ration)),
            )
            shouldThrow<ChainOverlapException> { later().adding(sameId) }.message shouldBe refusal
            shouldThrow<ChainOverlapException> {
                later().apply { updating(owning(x)) }.modelChangesToPersist
            }.message shouldBe refusal
        }
    }

    context("what stays shareable") {
        test("an earlier unit's aggregate that owns a model it changed, while a later unit writes something else") {
            val run = InstantiationContext.Run()
            val x = employee()
            val y = employee()
            val first = step(run, null, x, aggregates) { p ->
                update(owning(checkNotNull(p.employee).model().mutating { changeDepartment(away) }))
            }
            val second = step(run, first, y) { p ->
                update(checkNotNull(p.employee).model()) { changeDepartment(other) }
            }
            second.modelChangesToPersist.map { it.id }.toSet() shouldBe
                first.modelChangesToPersist.map { it.id }.toSet() + y.id()
        }
        test("a model an earlier unit kept, updated by a later unit through its own proof: one update") {
            val run = InstantiationContext.Run()
            val x = employee()
            val kept = step(run, null, x) { p -> notChanged(checkNotNull(p.employee).model()) }
            kept.modelChangesToPersist.single().shouldBeInstanceOf<NoopModel>()
            val moved = step(run, kept, x) { p -> update(checkNotNull(p.employee).model()) { changeDepartment(other) } }
            moved.modelChangesToPersist.single().shouldBeInstanceOf<UpdateModel<*, *>>()
                .model.shouldBeInstanceOf<Employee>().departmentId shouldBe other.id()
        }
        test("a model an earlier unit touched, updated by a later unit through its own proof: one update") {
            val run = InstantiationContext.Run()
            val x = employee()
            val touched = step(run, null, x) { p -> touch(checkNotNull(p.employee).model()) }
            val moved = step(run, touched, x) { p ->
                update(checkNotNull(p.employee).model()) { changeDepartment(other) }
            }
            moved.modelChangesToPersist.single().shouldBeInstanceOf<UpdateModel<*, *>>()
        }
        test("an unguarded model an earlier unit changed, extended by a later unit") {
            val run = InstantiationContext.Run()
            val dept: Department<*> = department("Shared")
            val renamed = step(run, null, null, setOf(Department::class)) { update(dept) { rename("First") } }
            val held = renamed.modelChangesToPersist.single().model as Department<*>
            val again = step(run, renamed, null, setOf(Department::class)) { update(held) { rename("Second") } }
            again.modelChangesToPersist.single().model.shouldBeInstanceOf<Department<*>>().name shouldBe "Second"
            again.modelChangesToPersist.single().model shouldBeSameInstanceAs
                (again.result as Department<*>)
        }
    }
})
