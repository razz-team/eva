package com.razz.eva.repository

import com.razz.eva.domain.Department.OwnedDepartment
import com.razz.eva.domain.DepartmentId.Companion.randomDepartmentId
import com.razz.eva.domain.DeptAggregate
import com.razz.eva.domain.Employee
import com.razz.eva.domain.EmployeeId
import com.razz.eva.domain.ModelState.PersistentState.Companion.persistentState
import com.razz.eva.domain.Name
import com.razz.eva.domain.Ration.BUBALEH
import com.razz.eva.domain.Version.Companion.V1
import com.razz.eva.domain.Version.Companion.version
import com.razz.eva.persistence.PersistenceException.StaleRecordException
import com.razz.eva.persistence.executor.FakeMemorizingQueryExecutor
import com.razz.eva.persistence.executor.FakeMemorizingQueryExecutor.ExecutionStep.StoreExecuted
import com.razz.eva.persistence.executor.QueryExecutor
import com.razz.eva.repository.TransactionalContext.Companion.transactionalContext
import com.razz.eva.test.schema.enums.DepartmentsState
import com.razz.eva.test.schema.tables.records.DepartmentsRecord
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldBeTypeOf
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.SQLDialect.POSTGRES
import org.jooq.StoreQuery
import org.jooq.Table
import org.jooq.conf.ParamType.INLINED
import org.jooq.impl.DSL
import java.time.Instant
import java.util.UUID
import java.util.UUID.randomUUID

/** A touch sets the version alone, on the condition that the stored version is the model's. */
class JooqRepositoryTouchSpec : FunSpec({

    val dslContext = DSL.using(POSTGRES)
    val createdAt = Instant.parse("2026-01-01T00:00:00Z")
    val updatedAt = Instant.parse("2026-01-02T00:00:00Z")
    val context = transactionalContext(Instant.parse("2026-01-03T00:00:00Z"))
    val boss = EmployeeId(randomUUID())

    fun stored(id: UUID, version: Long) = DepartmentsRecord().apply {
        setId(id)
        setName("touched")
        setBoss(boss.id)
        setHeadcount(1)
        setRation(BUBALEH.name)
        setState(DepartmentsState.OWNED)
        setRecordUpdatedAt(updatedAt)
        setRecordCreatedAt(createdAt)
        setVersion(version)
    }

    fun department() = OwnedDepartment(
        id = randomDepartmentId(),
        name = "touched",
        headcount = 1,
        ration = BUBALEH,
        boss = boss,
        modelState = persistentState(V1, null),
    )

    // a store that matches no row, as when another write moved the stored version first
    val matchingNone = object : QueryExecutor by FakeMemorizingQueryExecutor() {
        override suspend fun <RIN : Record, ROUT : Record> executeStore(
            dslContext: DSLContext,
            jooqQuery: StoreQuery<RIN>,
            table: Table<ROUT>,
            returning: Collection<Field<*>>?,
        ): List<ROUT> = listOf()
    }

    fun touchSql(id: UUID, partition: String) = """
        update "departments" set "version" = ("departments"."version" + 1)
        where ("departments"."id" = cast('$id' as uuid) and "departments"."version" = 1$partition)
    """.trim().replace(Regex("\\s+"), " ")

    test("sets only the version, one past the model's, where the stored version is the model's") {
        val executor = FakeMemorizingQueryExecutor()
        val department = department()
        executor.expectQueryFor(stored(department.id().id, 2))
        val touched = DepartmentRepository(executor, dslContext).touch(context, department)
        val store = executor.lastExecution.shouldBeTypeOf<StoreExecuted>()
        store.jooqQuery.getSQL(INLINED).replace(Regex("\\s+"), " ") shouldBe
            touchSql(department.id().id, " and \"departments\".\"ration\" = 'BUBALEH'")
        touched.shouldBeTypeOf<OwnedDepartment>()
        touched.id() shouldBe department.id()
        touched.version() shouldBe version(2)
        touched.isPersisted() shouldBe true
    }

    test("throws a stale record when no stored row has the model's version") {
        val department = department()
        shouldThrow<StaleRecordException> { DepartmentRepository(matchingNone, dslContext).touch(context, department) }
            .modelIds shouldBe setOf(department.id())
    }

    test("refuses a model with unsaved changes before it writes") {
        val executor = FakeMemorizingQueryExecutor()
        shouldThrow<IllegalArgumentException> {
            DepartmentRepository(executor, dslContext).touch(context, department().rename("renamed"))
        }.message shouldBe "Can touch only a stored model with no unsaved changes"
        executor.executionHistory shouldBe listOf()
    }

    test("an aggregate's touch sets its own version alone, and returns it with the models it owns") {
        val executor = FakeMemorizingQueryExecutor()
        val employee = Employee(
            EmployeeId(), Name("Ada", "Lovelace"), randomDepartmentId(), "ada@test.com", BUBALEH,
            persistentState(V1, null),
        )
        val aggregate = DeptAggregate(
            randomDepartmentId(), "touched", boss, 1, BUBALEH, listOf(employee), persistentState(V1, null),
        )
        executor.expectQueryFor(stored(aggregate.id().id, 2))
        val repo = DeptAggregateRepository(
            executor, dslContext, EmployeeRepository(executor, dslContext), DeptBadgeRepository(executor, dslContext),
        )
        val touched = repo.touch(context, aggregate)
        val store = executor.lastExecution.shouldBeTypeOf<StoreExecuted>()
        store.jooqQuery.getSQL(INLINED).replace(Regex("\\s+"), " ") shouldBe touchSql(aggregate.id().id, "")
        touched.version() shouldBe version(2)
        touched.employees.single() shouldBeSameInstanceAs employee
    }

    test("an aggregate's touch throws a stale record when no stored row has its version") {
        val aggregate = DeptAggregate(
            randomDepartmentId(), "touched", boss, 1, BUBALEH, listOf<Employee>(), persistentState(V1, null),
        )
        val repo = DeptAggregateRepository(
            matchingNone, dslContext, EmployeeRepository(matchingNone, dslContext),
            DeptBadgeRepository(matchingNone, dslContext),
        )
        shouldThrow<StaleRecordException> { repo.touch(context, aggregate) }.modelIds shouldBe setOf(aggregate.id())
    }
})
