package com.razz.eva.repository

import com.razz.eva.domain.DepartmentEvent
import com.razz.eva.domain.DepartmentId
import com.razz.eva.domain.DepartmentId.Companion.randomDepartmentId
import com.razz.eva.domain.DeptAggregate
import com.razz.eva.domain.DeptAggregate.Companion.newDeptAggregate
import com.razz.eva.domain.DeptBadge
import com.razz.eva.domain.Employee
import com.razz.eva.domain.Employee.Companion.newEmployee
import com.razz.eva.domain.EmployeeId
import com.razz.eva.domain.ModelState.PersistentState
import com.razz.eva.domain.Name
import com.razz.eva.domain.OwnedEntities
import com.razz.eva.domain.loadedOwnedEntities
import com.razz.eva.domain.Ration
import com.razz.eva.domain.Ration.BUBALEH
import com.razz.eva.domain.Version.Companion.V1
import com.razz.eva.domain.Version.Companion.version
import com.razz.eva.persistence.PersistenceException.ConnectionException
import com.razz.eva.persistence.executor.QueryExecutor
import com.razz.eva.test.repository.RepositorySpec
import com.razz.eva.test.repository.WritableModelRepository
import com.razz.eva.test.schema.Tables.DEPARTMENTS
import com.razz.eva.test.schema.Tables.DEPT_BADGES
import com.razz.eva.test.schema.enums.DepartmentsState
import com.razz.eva.test.schema.tables.records.DepartmentsRecord
import com.razz.eva.test.schema.tables.records.DeptBadgesRecord
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.Select
import org.jooq.Table
import java.sql.SQLException
import java.util.UUID
import java.util.UUID.randomUUID
import kotlin.reflect.KClass

class OwnedEntitiesRepositorySpec : RepositorySpec(TestEvaRepositoryHelper, {

    val badgeRepo = DeptBadgeRepository(executor, dslContext)
    val employeeRepo = EmployeeRepository(executor, dslContext)
    fun badges(dept: DeptAggregate<*>) = dept.badges.toList()
    suspend fun storedDept(vararg badges: Pair<String, Int>): DepartmentId {
        val tag = randomUUID().toString().take(8)
        val dept = newDeptAggregate("owned-$tag", EmployeeId(), BUBALEH)
        val repo = DeptAggregateRepository(executor, dslContext, employeeRepo, badgeRepo)
        inTransaction { ctx ->
            repo.add(ctx, dept)
            val rows = badges.map { (name, level) -> DeptBadge(dept.id(), name, level) }
            if (rows.isNotEmpty()) badgeRepo.add(ctx, rows)
        }
        return dept.id()
    }

    Given("Departments that own badges, read through a recording executor") {
        val recording = RecordingExecutor(executor)
        val repo = DeptAggregateRepository(recording, dslContext, employeeRepo, badgeRepo)
        val first = storedDept("gold" to 1, "silver" to 2)
        val second = storedDept("bronze" to 1)
        val tag = randomUUID().toString().take(8)
        inTransaction { ctx ->
            employeeRepo.add(ctx, newEmployee(Name("Ada", tag), first, "$tag@razz.team", BUBALEH))
        }

        When("One department is found") {
            recording.selects.clear()
            val found = checkNotNull(repo.find(first))

            Then("It holds its badges and its employee, loaded with one badge select after the root select") {
                badges(found) shouldContainExactlyInAnyOrder listOf(
                    DeptBadge(first, "gold", 1),
                    DeptBadge(first, "silver", 2),
                )
                found.employees.map { it.name } shouldBe listOf(Name("Ada", tag))
                recording.selects.map { it.table } shouldBe listOf("departments", "dept_badges")
            }
        }

        When("Both are listed") {
            recording.selects.clear()
            val listed = repo.list(listOf(first, second)).associateBy { it.id() }

            Then("Each holds its own badges, loaded with one badge select for both") {
                badges(listed.getValue(first)) shouldContainExactlyInAnyOrder listOf(
                    DeptBadge(first, "gold", 1),
                    DeptBadge(first, "silver", 2),
                )
                badges(listed.getValue(second)) shouldBe listOf(DeptBadge(second, "bronze", 1))
                recording.selects.map { it.table } shouldBe listOf("departments", "dept_badges")
            }
        }

        When("One department is found twice") {
            recording.selects.clear()
            repo.find(first)
            repo.find(first)

            Then("Each read loads the badges again") {
                recording.selects.map { it.table } shouldBe
                    listOf("departments", "dept_badges", "departments", "dept_badges")
            }
        }
    }

    Given("Departments listed in a set of three and in a set of five") {
        val repo = DeptAggregateRepository(executor, dslContext, employeeRepo, badgeRepo)
        val departments = (1..5).map { level -> storedDept("only" to level, "shared" to 10 + level) }

        When("Three are listed with an IN list and five with = ANY") {
            val three = repo.list(departments.take(3))
            val five = repo.list(departments)

            Then("Every department holds the rows its id owns") {
                for (listed in listOf(three, five)) {
                    for (dept in listed) {
                        val level = departments.indexOf(dept.id()) + 1
                        badges(dept) shouldContainExactlyInAnyOrder listOf(
                            DeptBadge(dept.id(), "only", level),
                            DeptBadge(dept.id(), "shared", 10 + level),
                        )
                    }
                }
                three.map { it.id() } shouldContainExactlyInAnyOrder departments.take(3)
                five.map { it.id() } shouldContainExactlyInAnyOrder departments
            }
        }
    }

    Given("A department that owns more than a thousand badges") {
        val repo = DeptAggregateRepository(executor, dslContext, employeeRepo, badgeRepo)
        val dept = storedDept(*(1..1_001).map { "badge-$it" to it }.toTypedArray())

        When("It is found") {
            val found = checkNotNull(repo.find(dept))

            Then("It holds every badge") {
                found.badges.size shouldBe 1_001
            }
        }
    }

    Given("An aggregate repository whose fromRecord builds the badges itself") {
        val spec = OwnedEntitySpec(badgeRepo, DEPT_BADGES.DEPARTMENT_ID)
        val repo = DeptRepo(executor, dslContext, listOf(spec)) { record, state, _ ->
            dept(record, state, loadedOwnedEntities())
        }
        val dept = storedDept("gold" to 1)

        When("A department is found") {
            val read = suspend { repo.find(dept) }

            Then("The read fails: the aggregate does not hold the badges the spec loaded") {
                shouldThrow<IllegalStateException> { read() }.message shouldBe "DeptRepo.fromRecord built aggregate " +
                    "[${dept.stringValue()}] without the DeptBadge entities its OwnedEntitySpec loads: pass " +
                    "owned.entities() to the aggregate"
            }
        }

        When("A new department is added") {
            val added = newDeptAggregate("owned-${randomUUID()}", EmployeeId(), BUBALEH)
            val write = suspend { inTransaction { ctx -> repo.add(ctx, added) } }

            Then("The write fails the same way, and nothing is stored") {
                shouldThrow<IllegalStateException> { write() }.message shouldBe "DeptRepo.fromRecord built " +
                    "aggregate [${added.id().stringValue()}] without the DeptBadge entities its OwnedEntitySpec " +
                    "loads: pass owned.entities() to the aggregate"
                DeptAggregateRepository(executor, dslContext, employeeRepo, badgeRepo).find(added.id()) shouldBe null
            }
        }
    }

    Given("An aggregate repository with no badge spec whose fromRecord asks for badges") {
        val repo = DeptRepo(executor, dslContext, listOf()) { record, state, owned ->
            dept(record, state, owned.entities())
        }
        val dept = storedDept()

        When("A department is found") {
            val read = suspend { repo.find(dept) }

            Then("The read fails, naming the entity class no spec loads") {
                shouldThrow<IllegalStateException> { read() }.message shouldBe "No OwnedEntitySpec loads DeptBadge " +
                    "entities: list one in the aggregate repository's ownedEntitySpecs"
            }
        }

        When("A new department is added") {
            val added = newDeptAggregate("owned-${randomUUID()}", EmployeeId(), BUBALEH)
            val write = suspend { inTransaction { ctx -> repo.add(ctx, added) } }

            Then("The write fails before it commits, since no read of the department would succeed") {
                shouldThrow<IllegalStateException> { write() }.message shouldBe "DeptRepo writes aggregate " +
                    "[${added.id().stringValue()}], which holds DeptBadge entities no OwnedEntitySpec loads, so no " +
                    "read of it would succeed: list one in ownedEntitySpecs"
                DeptAggregateRepository(executor, dslContext, employeeRepo, badgeRepo).find(added.id()) shouldBe null
            }
        }
    }

    Given("A badge repository whose key names a badge in every department") {
        val narrow = NarrowBadges(executor, dslContext)
        val name = "narrow-${randomUUID()}"
        val other = "narrow-${randomUUID()}"
        val first = storedDept(name to 1, other to 2)
        val second = storedDept(name to 1, other to 2)

        When("It deletes by that key, by a list of two keys, by the entity, and by a list of two entities") {
            val key = DeptBadge.Key(first, name)
            val deletes = listOf<suspend (TransactionalContext) -> Any>(
                { ctx -> narrow.delete(ctx, key) },
                { ctx -> narrow.delete(ctx, listOf(key, DeptBadge.Key(first, other))) },
                { ctx -> narrow.delete(ctx, DeptBadge(first, name, 1)) },
                { ctx -> narrow.delete(ctx, listOf(DeptBadge(first, name, 1), DeptBadge(first, other, 2))) },
            )
            val failures = deletes.map { delete ->
                runCatching { inTransaction { ctx -> delete(ctx) } }.exceptionOrNull()
            }

            Then("Each delete fails, and both departments keep their badges") {
                failures.map { it?.message } shouldBe List(4) {
                    "A DeptBadge key deleted 2 rows: an owned entity's key names exactly one row of its table, so it " +
                        "includes the owner's id"
                }
                badgeRepo.listByDepartment(first) shouldContainExactlyInAnyOrder
                    listOf(DeptBadge(first, name, 1), DeptBadge(first, other, 2))
                badgeRepo.listByDepartment(second) shouldContainExactlyInAnyOrder
                    listOf(DeptBadge(second, name, 1), DeptBadge(second, other, 2))
            }
        }
    }

    Given("An aggregate repository with two specs for the badges") {
        val build = {
            DeptRepo(
                executor, dslContext,
                listOf(
                    OwnedEntitySpec(badgeRepo, DEPT_BADGES.DEPARTMENT_ID),
                    OwnedEntitySpec(badgeRepo, DEPT_BADGES.DEPARTMENT_ID),
                ),
            ) { record, state, owned -> dept(record, state, owned.entities()) }
        }

        Then("It is refused when built") {
            shouldThrow<IllegalStateException> { build() }.message shouldBe "DeptRepo lists two OwnedEntitySpecs " +
                "for one entity class: an aggregate holds one OwnedEntities per class, so list one spec per class"
        }
    }

    Given("A badge repository that reads its rows as owned by another department") {
        val stranger = randomDepartmentId()
        val strangers = object : JooqOwnedEntityRepository<DeptBadge, DeptBadge.Key, DeptBadgesRecord>(
            executor, dslContext, DEPT_BADGES, DeptBadge::class,
        ) {
            override fun toRecord(entity: DeptBadge) =
                DeptBadgesRecord(entity.departmentId.id, entity.name, entity.level)
            override fun fromRecord(record: DeptBadgesRecord) = DeptBadge(stranger, record.name, record.level)
            override fun keyCondition(key: DeptBadge.Key) = badgeRepo.keyCondition(key)
        }
        val repo = DeptAggregateRepository(executor, dslContext, employeeRepo, badgeRepo)
        val spec = OwnedEntitySpec(strangers, DEPT_BADGES.DEPARTMENT_ID)
        val foreign = DeptRepo(executor, dslContext, listOf(spec)) { record, state, owned ->
            dept(record, state, owned.entities())
        }
        val dept = storedDept("gold" to 1)

        When("A department is found") {
            val read = suspend { foreign.find(dept) }

            Then("The read fails: the rows belong to a department it did not ask for") {
                shouldThrow<IllegalStateException> { read() }.message shouldBe "DeptRepo loaded DeptBadge entities " +
                    "owned by [${stranger.stringValue()}], aggregates the read did not ask for: an OwnedEntitySpec's " +
                    "ownedBy is the column that holds the owner's id"
                checkNotNull(repo.find(dept)).badges.toList() shouldBe listOf(DeptBadge(dept, "gold", 1))
            }
        }
    }

    Given("A badge repository built on an executor that cannot run a query") {
        val unusable = DeptBadgeRepository(mockk<QueryExecutor>(), dslContext)
        val dept = storedDept("gold" to 1)

        When("A department is found through an aggregate repository on a working executor") {
            val found = checkNotNull(DeptAggregateRepository(executor, dslContext, employeeRepo, unusable).find(dept))

            Then("The badges are read with the aggregate repository's executor") {
                found.badges.toList() shouldBe listOf(DeptBadge(dept, "gold", 1))
            }
        }

        When("The aggregate repository's executor loses its connection on the badge select") {
            val failing = RecordingExecutor(executor, failOn = "dept_badges")
            val read = suspend { DeptAggregateRepository(failing, dslContext, employeeRepo, badgeRepo).find(dept) }

            Then("The failure is mapped as a connection failure") {
                shouldThrow<ConnectionException> { read() }.cause.message shouldBe "connection lost"
            }
        }
    }

    Given("A writable model repository for departments") {
        val repo = DeptAggregateRepository(executor, dslContext, employeeRepo, badgeRepo)
        @Suppress("UNCHECKED_CAST")
        val aggregateClass = DeptAggregate::class as KClass<DeptAggregate<List<Employee>>>
        val repos = ModelRepos(aggregateClass hasRepo repo)
        val writable = WritableModelRepository(TestEvaRepositoryHelper.txnManager, clock, repos)
        val other = newDeptAggregate("owned-${randomUUID()}", EmployeeId(), BUBALEH)
        val bare = newDeptAggregate("owned-${randomUUID()}", EmployeeId(), BUBALEH)
        val awarded = newDeptAggregate("owned-${randomUUID()}", EmployeeId(), BUBALEH)
            .let { it.award(DeptBadge(it.id(), "gold", 1)) }
        fun refusal(dept: DeptAggregate<*>) = "Aggregate [${dept.id().stringValue()}] holds DeptBadge entities with " +
            "changes, which a repository does not write: write it through a unit of work"

        When("It adds a department that holds no badge") {
            writable.add(bare)

            Then("The department is stored") {
                checkNotNull(repo.find(bare.id())).badges.toList() shouldBe listOf()
            }
        }

        When("It adds, or updates, a department whose badges changed") {
            val added = runCatching { writable.add(awarded) }.exceptionOrNull()
            val batch = runCatching { writable.add(listOf(other, awarded)) }.exceptionOrNull()
            val stored = checkNotNull(repo.find(storedDept()))
            val updated = runCatching { writable.update(stored.award(DeptBadge(stored.id(), "gold", 1))) }
                .exceptionOrNull()
            val renamed = checkNotNull(repo.find(storedDept()))
            val batchUpdated = runCatching {
                val renaming = renamed.rename("renamed-${renamed.id().stringValue()}")
                writable.update(listOf(renaming, stored.award(DeptBadge(stored.id(), "gold", 1))))
            }.exceptionOrNull()

            Then("Each write is refused, and nothing is stored") {
                added?.message shouldBe refusal(awarded)
                batch?.message shouldBe refusal(awarded)
                updated?.message shouldBe refusal(stored)
                batchUpdated?.message shouldBe refusal(stored)
                checkNotNull(repo.find(renamed.id())).version() shouldBe V1
                repo.find(awarded.id()) shouldBe null
                repo.find(other.id()) shouldBe null
                checkNotNull(repo.find(stored.id())).version() shouldBe V1
            }
        }
    }

    Given("New departments that hold badges, added and updated through the repository") {
        val repo = DeptAggregateRepository(executor, dslContext, employeeRepo, badgeRepo)
        fun newDept(level: Int): DeptAggregate<List<Employee>> {
            val tag = randomUUID().toString().take(8)
            val dept = newDeptAggregate("owned-$tag", EmployeeId(), BUBALEH)
            return dept.award(DeptBadge(dept.id(), "gold", level))
        }

        When("One is added, then renamed with another badge and updated") {
            val added = inTransaction { ctx -> repo.add(ctx, newDept(1)) }
            val updated = inTransaction { ctx ->
                val renamed = added.rename("renamed-${added.id().stringValue()}")
                repo.update(ctx, renamed.award(DeptBadge(added.id(), "silver", 2)))
            }

            Then("Each write stores the root only, and returns it holding its badges as a unit of work would") {
                added.version() shouldBe V1
                badges(added) shouldBe listOf(DeptBadge(added.id(), "gold", 1))
                updated.version() shouldBe version(2)
                badges(updated) shouldBe listOf(DeptBadge(added.id(), "gold", 1), DeptBadge(added.id(), "silver", 2))
                badgeRepo.listByDepartment(added.id()) shouldBe listOf()
            }
        }

        When("Two are added in one batch, then updated in one batch") {
            val added = inTransaction { ctx -> repo.add(ctx, listOf(newDept(1), newDept(2))) }
            val updated = inTransaction { ctx ->
                repo.update(ctx, added.map { it.award(DeptBadge(it.id(), "silver", 5)) })
            }

            Then("Each write stores the roots only, and returns them holding their badges as a unit of work would") {
                added.map { badgeRepo.listByDepartment(it.id()) } shouldBe listOf(listOf(), listOf())
                added.map { it.version() } shouldBe listOf(V1, V1)
                added.map { badges(it).map(DeptBadge::level) } shouldBe listOf(listOf(1), listOf(2))
                updated.map { it.version() } shouldBe listOf(version(2), version(2))
                updated.associate { it.id() to badges(it).map(DeptBadge::name) } shouldBe
                    added.associate { it.id() to listOf("gold", "silver") }
            }
        }
    }
})

private fun dept(
    record: DepartmentsRecord,
    state: PersistentState<DepartmentId, DepartmentEvent>,
    badges: OwnedEntities<DeptBadge, DeptBadge.Key>,
) = DeptAggregate(
    DepartmentId(record.id), record.name, EmployeeId(record.boss), record.headcount, Ration.valueOf(record.ration),
    listOf<Employee>(), badges, state,
)

// A badge repository whose key condition names the badge only, so a key matches that badge in every department.
private class NarrowBadges(
    executor: QueryExecutor,
    dslContext: DSLContext,
) : JooqOwnedEntityRepository<DeptBadge, DeptBadge.Key, DeptBadgesRecord>(
    executor, dslContext, DEPT_BADGES, DeptBadge::class,
) {
    override fun toRecord(entity: DeptBadge) = DeptBadgesRecord(entity.departmentId.id, entity.name, entity.level)

    override fun fromRecord(record: DeptBadgesRecord) =
        DeptBadge(DepartmentId(record.departmentId), record.name, record.level)

    override fun keyCondition(key: DeptBadge.Key): Condition = DEPT_BADGES.NAME.eq(key.name)
}

// An aggregate repository of departments whose fromRecord the spec writes, with the entity specs it lists.
private class DeptRepo(
    executor: QueryExecutor,
    dslContext: DSLContext,
    ownedEntitySpecs: List<OwnedEntitySpec<UUID, DepartmentId, *, *, *>>,
    private val build: (DepartmentsRecord, PersistentState<DepartmentId, DepartmentEvent>, Owned) ->
    DeptAggregate<List<Employee>>,
) : JooqAggregateRepository<UUID, DepartmentId, DeptAggregate<List<Employee>>, DepartmentEvent, DepartmentsRecord>(
    queryExecutor = executor,
    dslContext = dslContext,
    table = DEPARTMENTS,
    ownedEntitySpecs = ownedEntitySpecs,
) {
    override fun toRecord(model: DeptAggregate<List<Employee>>) = DepartmentsRecord().apply {
        setName(model.name)
        setBoss(model.boss.id)
        setHeadcount(model.headcount)
        setRation(model.ration.name)
        setState(DepartmentsState.OWNED)
    }

    override fun fromRecord(
        record: DepartmentsRecord,
        modelState: PersistentState<DepartmentId, DepartmentEvent>,
        owned: Owned,
    ) = build(record, modelState, owned)
}

// Records the table each select reads, in run order, and fails the select on [failOn] as a lost connection.
private class RecordingExecutor(
    private val delegate: QueryExecutor,
    private val failOn: String? = null,
) : QueryExecutor by delegate {

    class Selected(val table: String)

    val selects = mutableListOf<Selected>()

    override suspend fun <R : Record> executeSelect(
        dslContext: DSLContext,
        jooqQuery: Select<R>,
        table: Table<R>,
    ): List<R> {
        val from = Regex("from \"?([a-z_]+)\"?").find(dslContext.render(jooqQuery))?.groupValues?.get(1) ?: "?"
        selects += Selected(from)
        if (from == failOn) throw SQLException("connection lost", "08006")
        return delegate.executeSelect(dslContext, jooqQuery, table)
    }

    override fun extractConnectionException(ex: Exception): ConnectionException? = when {
        ex is SQLException && ex.sqlState == "08006" -> ConnectionException(ex)
        else -> delegate.extractConnectionException(ex)
    }
}
