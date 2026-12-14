package com.razz.eva.uow

import com.razz.eva.domain.Aggregate
import com.razz.eva.domain.DepartmentEvent
import com.razz.eva.domain.DepartmentEvent.OwnedDepartmentCreated
import com.razz.eva.domain.DepartmentId
import com.razz.eva.domain.DepartmentId.Companion.randomDepartmentId
import com.razz.eva.domain.DeptAggregate
import com.razz.eva.domain.EmployeeId
import com.razz.eva.domain.ModelState.NewState.Companion.newState
import com.razz.eva.domain.Ration.BUBALEH

/** An aggregate that owns no entities itself and owns a department that does. */
internal class Holding(
    id: DepartmentId,
    dept: DeptAggregate<*>,
) : Aggregate<DepartmentId, DepartmentEvent>(
    id,
    newState(OwnedDepartmentCreated(id, "holding", EmployeeId(), 1, BUBALEH)),
    listOf(dept),
    listOf(),
) {
    companion object {
        fun newHolding(dept: DeptAggregate<*>) = Holding(randomDepartmentId(), dept)
    }
}
