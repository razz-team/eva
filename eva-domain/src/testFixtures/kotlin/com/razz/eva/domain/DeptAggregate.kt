// detekt's parser predates context parameters and misreads their colon
@file:Suppress("SpacingAroundColon")

package com.razz.eva.domain

import com.razz.eva.domain.DepartmentEvent.BadgeAwarded
import com.razz.eva.domain.DepartmentEvent.BadgeRevoked
import com.razz.eva.domain.DepartmentEvent.OwnedDepartmentCreated
import com.razz.eva.domain.ModelState.NewState.Companion.newState
import java.util.Objects
import java.util.UUID.randomUUID

/**
 * Test aggregate model that maps to the same `departments` table as [Department],
 * but carries child models via a nullable-bounded type parameter.
 *
 * - `E : List<Employee>?` -- collection model child (employees in this department)
 * - [badges] -- owned entities, written when the aggregate is added or updated
 *
 * `DeptAggregate<List<Employee>>` - loaded aggregate (children accessible)
 * `DeptAggregate<Nothing?>` - root-only (children are null, nullable typing prevents access)
 */
class DeptAggregate<E : List<Employee>?>(
    id: DepartmentId,
    val name: String,
    val boss: EmployeeId,
    val headcount: Int,
    val ration: Ration,
    val employees: E,
    val badges: OwnedEntities<DeptBadge, DeptBadge.Key>,
    private val modelState: ModelState<DepartmentId, DepartmentEvent>,
) : Aggregate<DepartmentId, DepartmentEvent>(id, modelState, listOfNotNull(employees).flatten(), listOf(badges)) {

    // For specs that hold no badges: a new aggregate starts with none, a stored one as if it was loaded with none.
    constructor(
        id: DepartmentId,
        name: String,
        boss: EmployeeId,
        headcount: Int,
        ration: Ration,
        employees: E,
        modelState: ModelState<DepartmentId, DepartmentEvent>,
    ) : this(id, name, boss, headcount, ration, employees, noBadges(modelState), modelState)

    fun raise(event: DepartmentEvent) = raiseEvent(event)

    fun rename(newName: String): DeptAggregate<E> {
        check(newName != name) { "Same name" }
        return DeptAggregate(
            id(), newName, boss, headcount, ration, employees, badges,
            raise(DepartmentEvent.NameChanged(id(), name, newName)),
        )
    }

    /** Awards [badge], or changes the level of the badge awarded under its name. */
    context(_: Witness<DepartmentId>)
    fun award(badge: DeptBadge): DeptAggregate<E> = DeptAggregate(
        id(), name, boss, headcount, ration, employees, badges + badge,
        raiseEvent(BadgeAwarded(id(), badge.name, badge.level)),
    )

    context(_: Witness<DepartmentId>)
    fun revoke(badgeName: String): DeptAggregate<E> = DeptAggregate(
        id(), name, boss, headcount, ration, employees, badges - DeptBadge.Key(id(), badgeName),
        raiseEvent(BadgeRevoked(id(), badgeName)),
    )

    /** Changes the badges with no event: a stored aggregate refuses that. */
    fun silentlyAward(badge: DeptBadge): DeptAggregate<E> =
        DeptAggregate(id(), name, boss, headcount, ration, employees, badges + badge, modelState)

    override fun equals(other: Any?): Boolean {
        return when (other) {
            is DeptAggregate<*> ->
                id() == other.id() &&
                    name == other.name &&
                    boss == other.boss &&
                    headcount == other.headcount &&
                    ration == other.ration
            else -> false
        }
    }

    override fun hashCode(): Int {
        return Objects.hash(id(), name, boss, headcount, ration)
    }

    companion object {
        private fun noBadges(modelState: ModelState<DepartmentId, DepartmentEvent>) = when (modelState) {
            is ModelState.NewState -> OwnedEntities.none<DeptBadge, DeptBadge.Key>()
            is ModelState.DirtyState, is ModelState.PersistentState -> loadedOwnedEntities<DeptBadge, DeptBadge.Key>()
        }

        fun newDeptAggregate(
            name: String,
            boss: EmployeeId,
            ration: Ration,
            employees: List<Employee> = listOf(),
        ): DeptAggregate<List<Employee>> {
            val depId = DepartmentId(randomUUID())
            return DeptAggregate(
                id = depId,
                name = name,
                boss = boss,
                headcount = 1,
                ration = ration,
                employees = employees,
                modelState = newState(
                    OwnedDepartmentCreated(depId, name, boss, 1, ration),
                ),
            )
        }
    }
}

fun DeptAggregate<List<Employee>>.addEmployee(
    employee: Employee,
): DeptAggregate<List<Employee>> {
    check(employee.ration == ration) { "Ration should match" }
    return DeptAggregate(
        id(), name, boss, headcount.inc(), ration, employees + employee, badges,
        raise(DepartmentEvent.EmployeeAdded(id(), employee.id(), headcount.inc())),
    )
}
