package com.razz.eva.repository

import com.razz.eva.domain.DepartmentId
import com.razz.eva.domain.DeptBadge
import com.razz.eva.persistence.executor.QueryExecutor
import com.razz.eva.test.schema.Tables.DEPT_BADGES
import com.razz.eva.test.schema.tables.records.DeptBadgesRecord
import org.jooq.Condition
import org.jooq.DSLContext

class DeptBadgeRepository(
    queryExecutor: QueryExecutor,
    dslContext: DSLContext,
) : JooqOwnedEntityRepository<DeptBadge, DeptBadge.Key, DeptBadgesRecord>(
    queryExecutor, dslContext, DEPT_BADGES, DeptBadge::class,
) {

    override fun toRecord(entity: DeptBadge): DeptBadgesRecord =
        DeptBadgesRecord(entity.departmentId.id, entity.name, entity.level)

    override fun fromRecord(record: DeptBadgesRecord): DeptBadge =
        DeptBadge(DepartmentId(record.departmentId), record.name, record.level)

    override fun keyCondition(key: DeptBadge.Key): Condition =
        DEPT_BADGES.DEPARTMENT_ID.eq(key.departmentId.id).and(DEPT_BADGES.NAME.eq(key.name))

    suspend fun listByDepartment(departmentId: DepartmentId): List<DeptBadge> =
        listAllWhere(DEPT_BADGES.DEPARTMENT_ID.eq(departmentId.id), limit = 10_000)
}
