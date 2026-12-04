package com.razz.eva.uow.guarded

import com.razz.eva.domain.Department
import com.razz.eva.domain.DepartmentEvent
import com.razz.eva.domain.DeptAggregate
import com.razz.eva.domain.DeptAggregate.Companion.newDeptAggregate
import com.razz.eva.domain.Employee
import com.razz.eva.domain.EmployeeEvent.EmployeeCreated
import com.razz.eva.domain.EmployeeId.Companion.randomEmployeeId
import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelEvent
import com.razz.eva.domain.ModelState.NewState.Companion.newState
import com.razz.eva.domain.Name
import com.razz.eva.domain.Ration.BUBALEH
import com.razz.eva.domain.mutating
import com.razz.eva.events.UowEvent
import com.razz.eva.uow.Changes
import com.razz.eva.uow.Clocks.fixedUTC
import com.razz.eva.uow.Clocks.millisUTC
import com.razz.eva.uow.ExecutionContext
import com.razz.eva.uow.InstantiationContext
import com.razz.eva.uow.PersistedRow
import com.razz.eva.uow.TestPrincipal
import com.razz.eva.uow.composable.ChangesDsl
import com.razz.eva.uow.composable.UnitOfWork
import com.razz.eva.uow.guarded.Fixtures.department
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.opentelemetry.api.OpenTelemetry
import kotlin.reflect.KClass

/** How a chain's events are split into its units' rows: each event goes to the first unit whose changes hold it. */
class ChainRowsSpec : FunSpec({

    val clock = fixedUTC(millisUTC().instant())
    val departments = Guarding(Department.OrphanedDepartment::class)
    val away = department("Away")
    val aggregateAndEmployee: Set<KClass<out Model<*, *>>> = setOf(DeptAggregate::class, Employee::class)
    val departmentOnly: Set<KClass<out Model<*, *>>> = setOf(Department::class)

    // One unit of a chain, its block run as the executor runs it: started from the units before, with their locks.
    suspend fun unit(
        run: InstantiationContext.Run,
        earlier: Ran<TestPrincipal>?,
        guarding: Guarding,
        unguarded: Set<KClass<out Model<*, *>>>,
        body: suspend GuardedChangesDsl<TestProof<*>>.() -> Any,
    ): Ran<TestPrincipal> {
        val context = ExecutionContext(
            clock,
            OpenTelemetry.noop(),
            inheritedChanges = earlier?.changes?.let {
                checkNotNull(it.accumulator).handOffToNextUnit(locksOf(it, guarding))
            },
            attempt = InstantiationContext.External(0, TestPrincipal, run),
        )
        val uow = object : GuardedUnitOfWork<TestPrincipal, TestProof<*>, StepParams, Any>(
            context, Configuration.default(), guarding, unguarded,
        ) {
            override suspend fun tryPerform(principal: TestPrincipal, params: StepParams) = changes { body() }
        }
        val prepared = Prepared(
            uow = uow,
            idempotencyKey = null,
            perform = { uow.tryPerform(it, StepParams(null)) },
            failed = { throw it },
            row = { id, events -> PersistedRow(id, "unit", StepParams(null), events) },
        )
        return Ran(prepared, UowEvent.Id.random(), prepared.perform(TestPrincipal), identity = null)
    }
    fun child(body: suspend ChangesDsl.() -> Any) = { ctx: ExecutionContext ->
        object : UnitOfWork<TestPrincipal, ChildParams, Any>(ctx) {
            override fun name() = "Child"
            override suspend fun tryPerform(principal: TestPrincipal, params: ChildParams) = changes { body() }
        }
    }
    fun events(changes: Changes<*>): List<ModelEvent<*>> = changes.modelChangesToPersist.flatMap { it.modelEvents }

    // the rows' events by name; every event the chain writes is in exactly one row, as the same instance
    fun split(units: List<Ran<TestPrincipal>>): List<List<String>> {
        val final = units.last().changes
        val rows = rowsOf(units, final)
        val written = rows.flatMap { it.modelEvents }
        written.size shouldBe events(final).size
        events(final).forEach { event -> written.count { it === event } shouldBe 1 }
        rows.map { it.id } shouldBe units.map { it.rowId }
        return rows.map { row -> row.modelEvents.map { it.eventName() } }
    }
    fun hire(department: DeptAggregate<*>): Employee {
        val id = randomEmployeeId()
        val name = Name("Ada", "Lovelace")
        return Employee(
            id, name, department.id(), "ada@test.com", BUBALEH,
            newState(EmployeeCreated(id, name, department.id(), "ada@test.com", BUBALEH)),
        )
    }
    fun aggregateOwning(employee: Employee) =
        newDeptAggregate("Agg", randomEmployeeId(), BUBALEH, listOf(employee))

    test("an unguarded department each unit renames again: one event in each row") {
        val run = InstantiationContext.Run()
        val dept: Department<*> = department("Shared")
        val a = unit(run, null, EmployeesGuarded, departmentOnly) { update(dept) { rename("First") } }
        val heldA = a.changes.modelChangesToPersist.single().model as Department<*>
        val b = unit(run, a, EmployeesGuarded, departmentOnly) { update(heldA) { rename("Second") } }
        val heldB = b.changes.modelChangesToPersist.single().model as Department<*>
        val c = unit(run, b, EmployeesGuarded, departmentOnly) { update(heldB) { rename("Third") } }
        split(listOf(a, b, c)) shouldBe listOf(listOf("NameChanged"), listOf("NameChanged"), listOf("NameChanged"))
    }

    test("an aggregate one unit adds, whose new employee a later unit adds again, extended") {
        val run = InstantiationContext.Run()
        val employee = hire(newDeptAggregate("Base", randomEmployeeId(), BUBALEH))
        val agg = aggregateOwning(employee)
        val a = unit(run, null, departments, aggregateAndEmployee) { add(agg) }
        val b = unit(run, a, departments, aggregateAndEmployee) { add(employee.mutating { changeDepartment(away) }) }
        split(listOf(a, b)) shouldBe listOf(
            listOf("OwnedDepartmentCreated", "EmployeeCreated"),
            listOf("DepartmentChanged"),
        )
    }

    test("an aggregate one unit adds, that a later unit extends with the employee it owns") {
        val run = InstantiationContext.Run()
        val employee = hire(newDeptAggregate("Base", randomEmployeeId(), BUBALEH))
        val agg = aggregateOwning(employee)
        val a = unit(run, null, departments, aggregateAndEmployee) { add(agg) }
        val extended = DeptAggregate(
            agg.id(), "Renamed", agg.boss, agg.headcount, agg.ration,
            listOf(employee.mutating { changeDepartment(away) }),
            agg.raise(DepartmentEvent.NameChanged(agg.id(), agg.name, "Renamed")),
        )
        val b = unit(run, a, departments, aggregateAndEmployee) { update(extended) }
        split(listOf(a, b)) shouldBe listOf(
            listOf("OwnedDepartmentCreated", "EmployeeCreated"),
            listOf("NameChanged", "DepartmentChanged"),
        )
    }

    test("an employee a later unit's aggregate no longer owns: its event is in no row, the first unit's included") {
        val run = InstantiationContext.Run()
        val employee = hire(newDeptAggregate("Base", randomEmployeeId(), BUBALEH))
        val agg = aggregateOwning(employee)
        val a = unit(run, null, departments, aggregateAndEmployee) { add(agg) }
        val without = DeptAggregate(
            agg.id(), "Renamed", agg.boss, agg.headcount, agg.ration, listOf<Employee>(),
            agg.raise(DepartmentEvent.NameChanged(agg.id(), agg.name, "Renamed")),
        )
        val b = unit(run, a, departments, aggregateAndEmployee) { update(without) }
        split(listOf(a, b)) shouldBe listOf(listOf("OwnedDepartmentCreated"), listOf("NameChanged"))
    }

    test("a department a later unit's composed child renames again goes to that unit's row") {
        val run = InstantiationContext.Run()
        val dept: Department<*> = department("Shared")
        val a = unit(run, null, EmployeesGuarded, departmentOnly) { update(dept) { rename("First") } }
        val heldA = a.changes.modelChangesToPersist.single().model as Department<*>
        val b = unit(run, a, EmployeesGuarded, departmentOnly) {
            execute(child { update(heldA) { rename("Second") } }, TestPrincipal) { ChildParams }
        }
        split(listOf(a, b)) shouldBe listOf(listOf("NameChanged"), listOf("NameChanged"))
    }

    test("a touch before an update, and an update before a touch: the touch's row holds no event") {
        val first: Department<*> = department("One")
        val run = InstantiationContext.Run()
        val a = unit(run, null, EmployeesGuarded, departmentOnly) { touch(first) }
        val b = unit(run, a, EmployeesGuarded, departmentOnly) { update(first) { rename("Two") } }
        split(listOf(a, b)) shouldBe listOf(listOf(), listOf("NameChanged"))
        val second: Department<*> = department("Three")
        val other = InstantiationContext.Run()
        val c = unit(other, null, EmployeesGuarded, departmentOnly) { update(second) { rename("Four") } }
        val d = unit(other, c, EmployeesGuarded, departmentOnly) { touch(second) }
        split(listOf(c, d)) shouldBe listOf(listOf("NameChanged"), listOf())
    }

    test("a model that entered the chain already changed goes to the row of the unit that registers it") {
        val run = InstantiationContext.Run()
        val first: Department<*> = department("One")
        val changedBefore: Department<*> = department("Other").rename("Changed before the chain")
        val a = unit(run, null, EmployeesGuarded, departmentOnly) { update(first) { rename("Two") } }
        val b = unit(run, a, EmployeesGuarded, departmentOnly) { update(changedBefore) }
        split(listOf(a, b)) shouldBe listOf(listOf("NameChanged"), listOf("NameChanged"))
    }
})
