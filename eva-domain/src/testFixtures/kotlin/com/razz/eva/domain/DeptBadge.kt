package com.razz.eva.domain

/** A badge a department holds: one per name, and the table also keeps its level unique within the department. */
data class DeptBadge(
    val departmentId: DepartmentId,
    val name: String,
    val level: Int,
) : OwnedEntity<DepartmentId, DeptBadge.Key>() {

    override fun ownerId(): DepartmentId = departmentId

    override fun key(): Key = Key(departmentId, name)

    data class Key(
        val departmentId: DepartmentId,
        val name: String,
    ) : EntityKey<DeptBadge>
}
