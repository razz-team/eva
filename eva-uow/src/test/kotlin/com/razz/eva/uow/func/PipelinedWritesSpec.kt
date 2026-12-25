package com.razz.eva.uow.func

import com.razz.eva.domain.Department
import com.razz.eva.domain.Department.OwnedDepartment
import com.razz.eva.domain.DepartmentEvent.OwnedDepartmentCreated
import com.razz.eva.domain.DepartmentId.Companion.randomDepartmentId
import com.razz.eva.domain.DeptAggregate
import com.razz.eva.domain.Employee
import com.razz.eva.domain.Employee.Companion.newEmployee
import com.razz.eva.domain.EmployeeId.Companion.randomEmployeeId
import com.razz.eva.domain.ModelState.NewState.Companion.newState
import com.razz.eva.domain.Name
import com.razz.eva.domain.Ration.SHAKSHOUKA
import com.razz.eva.domain.Tag
import com.razz.eva.domain.mutating
import com.razz.eva.events.UowEvent
import com.razz.eva.persistence.ConnectionMode.REQUIRE_NEW
import com.razz.eva.persistence.PersistenceException.StaleRecordException
import com.razz.eva.persistence.PersistenceException.UniqueModelRecordViolationException
import com.razz.eva.persistence.config.DbNodeAddress
import com.razz.eva.persistence.config.ExecutorType
import com.razz.eva.persistence.config.MaxPoolSize
import com.razz.eva.persistence.executor.QueryExecutor
import com.razz.eva.repository.DepartmentRepository
import com.razz.eva.repository.DeptAggregateRepository
import com.razz.eva.repository.EmployeeRepository
import com.razz.eva.repository.EntityRepos
import com.razz.eva.repository.EventRepository
import com.razz.eva.repository.JooqEventRepository
import com.razz.eva.repository.ModelRepos
import com.razz.eva.repository.ModelRepository
import com.razz.eva.repository.TagRepository
import com.razz.eva.repository.TransactionalContext
import com.razz.eva.repository.hasEntityRepo
import com.razz.eva.repository.hasRepo
import com.razz.eva.test.domain.persistentStateV1
import com.razz.eva.test.schema.Tables.EMPLOYEES
import com.razz.eva.uow.AddEntity
import com.razz.eva.uow.AddModel
import com.razz.eva.uow.EntityChange
import com.razz.eva.uow.ModelChange
import com.razz.eva.uow.PersistOrder
import com.razz.eva.uow.PersistedRow
import com.razz.eva.uow.Persisting
import com.razz.eva.uow.TestPrincipal
import com.razz.eva.uow.TouchModel
import com.razz.eva.uow.UpdateEntity
import com.razz.eva.uow.UpdateModel
import com.razz.eva.uow.func.PersistenceBaseSpec.Companion.dbConfig
import com.razz.eva.uow.params.kotlinx.KotlinxParamsSerializer
import com.razz.eva.uow.params.kotlinx.UowParams
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.StoreQuery
import org.jooq.Table
import org.jooq.impl.DSL
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID.randomUUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private typealias Dept = DeptAggregate<List<Employee>>

/** Vert.x, where eva sends its own writes together. The spec runs on it whatever executor the build uses. */
class PipelinedWritesSpec : FunSpec({

    @Serializable
    data class Params(val name: String) : UowParams<Params> {
        override fun serialization() = serializer()
    }

    val modules = mutableListOf<TestModule>()
    fun moduleOn(executor: ExecutorType, node: DbNodeAddress, connections: Int) = TestModule(
        dbConfig.copy(nodes = listOf(node), executorType = executor, maxPoolSize = MaxPoolSize(connections)),
    ).also { modules += it }
    afterSpec { modules.forEach { it.close() } }

    val database = dbConfig.nodes.single()
    val setup = moduleOn(ExecutorType.VERTX, database, 2)
    val module = moduleOn(ExecutorType.VERTX, database, 1)

    fun unique() = randomUUID().toString().take(12)

    // a department whose repository has eva's own writes only, where that of the fixtures overrides update
    fun newDept(name: String): Dept {
        val id = randomDepartmentId()
        val boss = randomEmployeeId()
        val created = OwnedDepartmentCreated(id, name, boss, 1, SHAKSHOUKA)
        return DeptAggregate(id, name, boss, 1, SHAKSHOUKA, listOf(), newState(created))
    }

    fun hired(dept: Dept, email: String) = mutating {
        newEmployee(Name(unique(), unique()), dept.id(), email, SHAKSHOUKA)
    }

    fun moved(employee: Employee, to: Dept) = UpdateModel(
        employee.mutating {
            changeDepartment(OwnedDepartment(to.id(), to.name, to.boss, 1, SHAKSHOUKA, persistentStateV1()))
        },
    )

    fun TestModule.persisting(
        executor: QueryExecutor = queryExecutor,
        employees: EmployeeRepository = EmployeeRepository(executor, dslContext),
        events: EventRepository = JooqEventRepository(executor, dslContext),
    ) = Persisting(
        transactionManager = transactionManager,
        modelRepos = ModelRepos(
            @Suppress("UNCHECKED_CAST")
            DeptAggregate::class hasRepo
                DeptAggregateRepository(executor, dslContext, employees) as ModelRepository<*, DeptAggregate<*>>,
            Department::class hasRepo DepartmentRepository(executor, dslContext),
            Employee::class hasRepo employees,
        ),
        entityRepos = EntityRepos(Tag::class hasEntityRepo TagRepository(executor, dslContext)),
        eventRepository = events,
        paramsSerializer = KotlinxParamsSerializer(),
    )

    suspend fun Persisting.write(models: List<ModelChange>, entities: List<EntityChange> = listOf()) = persist(
        uowName = "Pipelined",
        params = Params("x"),
        principal = TestPrincipal,
        modelChanges = models,
        entityChanges = entities,
        now = setup.now,
        persistOrder = PersistOrder.Registration,
        connectionMode = REQUIRE_NEW,
    ).second

    suspend fun storedDept(): Dept = setup.persisting().write(listOf(AddModel(newDept(unique())))).single() as Dept
    suspend fun storedEmployees(count: Int, dept: Dept): List<Employee> =
        setup.persisting().write(List(count) { AddModel(hired(dept, unique())) }).map { it as Employee }
    suspend fun departmentOf(employee: Employee) = checkNotNull(setup.employeeRepo.find(employee.id())).departmentId

    fun connection(): Connection = DriverManager.getConnection(
        "jdbc:postgresql://${database.host()}:${database.port()}/${dbConfig.name}",
        "${dbConfig.user}",
        dbConfig.password.showPassword(),
    )

    // Runs [block] while another transaction holds the row it has written with [update]. Postgres ends that transaction
    // after ten seconds, so a unit of work that waits for the row fails its test instead of hanging it.
    suspend fun holding(update: String, block: suspend () -> Unit) {
        connection().use { other ->
            other.createStatement().execute("SET idle_in_transaction_session_timeout = '10s'")
            other.autoCommit = false
            other.createStatement().executeUpdate(update) shouldBe 1
            block()
            other.rollback()
        }
    }

    suspend fun holding(employee: Employee, block: suspend () -> Unit) =
        holding("UPDATE employees SET email = email WHERE id = '${employee.id()}'", block)

    suspend fun somebodyWaitsForALock() {
        val waiting = """
            SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'
        """
        connection().use { watching ->
            withTimeout(5.seconds) {
                while (watching.createStatement().executeQuery(waiting).run { next() && getInt(1) == 0 }) {
                    delay(10.milliseconds)
                }
            }
        }
    }

    context("round trips") {
        suspend fun requestsOf(executor: ExecutorType, updates: Int): List<Request> =
            PostgresProxy(database.host(), database.port()).use { proxy ->
                val proxied = moduleOn(executor, DbNodeAddress("127.0.0.1", proxy.port), 1).persisting()
                val (from, to) = List(2) { storedDept() }
                val (first, second) = List(2) { storedEmployees(updates, from) }
                // prepares the statements on the one connection
                proxied.write(first.map { moved(it, to) })
                // far longer than the unit of work takes to send its writes, so only a real wait counts
                proxy.recording(oneWay = Duration.ofMillis(100)) { proxied.write(second.map { moved(it, to) }) }
            }

        test("on Vert.x a unit of work takes three, however many models it writes") {
            listOf(1, 10).forEach { updates ->
                val requests = requestsOf(ExecutorType.VERTX, updates)
                requests.map { it.roundTrip } shouldBe listOf(1) + List(updates + 1) { 2 } + 3
                requests.first().statements shouldBe listOf("BEGIN")
                requests.last().statements shouldBe listOf("COMMIT")
            }
        }

        test("on JDBC it takes one for each write, with both event tables in the last, and one for the commit") {
            requestsOf(ExecutorType.JDBC, updates = 3).last().roundTrip shouldBe 5
        }
    }

    listOf(false, true).forEach { traced ->
        test("writes that depend on each other keep their order on any connection, traced: $traced") {
            val span = setup.openTelemetry.getTracer("spec").spanBuilder("units").startSpan()
            withContext(if (traced) Dispatchers.Default + span.asContextElement() else Dispatchers.Default) {
                // a statement a connection has not prepared yet is where the order could break
                repeat(6) { round ->
                    val fresh = moduleOn(ExecutorType.VERTX, database, 1)
                    val persisting = fresh.persisting()
                    if (round % 2 == 0) persisting.write(listOf(AddModel(newDept(unique()))))
                    if (round % 3 == 0) {
                        val (from, to) = List(2) { storedDept() }
                        persisting.write(listOf(moved(storedEmployees(1, from).single(), to)))
                    }
                    repeat(10) {
                        val taken = storedDept()
                        val moving = storedEmployees(1, taken).single()
                        val next = newDept(taken.name)
                        val hire = hired(next, unique())
                        persisting.write(
                            listOf(
                                UpdateModel(taken.rename(unique())),
                                AddModel(next),
                                AddModel(hire),
                                moved(moving, next),
                            ),
                        ).map { it.id() } shouldBe listOf(taken.id(), next.id(), hire.id(), moving.id())
                    }
                }
            }
            span.end()
        }
    }

    context("a lost race") {
        val home = storedDept()
        val away = storedDept()

        // read, and then changed by somebody else
        suspend fun stale(): Employee = storedEmployees(1, home).single().also { read ->
            setup.persisting().write(listOf(moved(read, away)))
        }

        test("stops the writes behind it in the database: they take no lock, and wait for none") {
            val behind = storedEmployees(1, home).single()
            holding(behind) {
                withTimeout(5.seconds) {
                    shouldThrow<StaleRecordException> {
                        module.persisting().write(listOf(moved(stale(), away), moved(behind, away)))
                    }
                }
            }
            departmentOf(behind) shouldBe home.id()
        }

        test("of a touch stops them as well") {
            val touched = stale()
            val behind = storedEmployees(1, home).single()
            holding(behind) {
                withTimeout(5.seconds) {
                    shouldThrow<StaleRecordException> {
                        module.persisting().write(listOf(TouchModel(touched), moved(behind, away)))
                    }.modelIds shouldBe setOf(touched.id())
                }
            }
        }

        test("of an entity stops them as well") {
            val behind = Tag.tag(randomUUID(), "held", "before")
            setup.persisting().write(models = listOf(), entities = listOf(AddEntity(behind)))
            holding("UPDATE tag SET value = value WHERE subject_id = '${behind.subjectId}'") {
                withTimeout(5.seconds) {
                    shouldThrow<IllegalStateException> {
                        module.persisting().write(
                            models = listOf(),
                            entities = listOf(
                                UpdateEntity(Tag.tag(randomUUID(), "missing", "x")),
                                UpdateEntity(behind.copy(value = "after")),
                            ),
                        )
                    }.message shouldBe "Entity not found for update"
                }
            }
        }

        test("is what the unit of work is told, whatever fails behind it") {
            val taken = storedEmployees(1, home).single().email
            repeat(20) {
                val lost = moved(stale(), away)
                val twin = AddModel(hired(home, taken))
                shouldThrow<StaleRecordException> { module.persisting().write(listOf(lost, twin)) }
                    .modelIds shouldBe setOf(lost.id)
                shouldThrow<UniqueModelRecordViolationException> { module.persisting().write(listOf(twin, lost)) }
                    .constraintName shouldBe "employees_email_idx"
            }
        }

        test("is not what the unit of work is told when an update breaks a unique index") {
            val taken = UpdateModel(home.rename(away.name))
            val behind = moved(storedEmployees(1, home).single(), away)
            shouldThrow<UniqueModelRecordViolationException> { module.persisting().write(listOf(taken, behind)) }
                .constraintName shouldBe "departments_name_key"
        }

        test("is what the unit of work is told when a write behind it fails before it is sent") {
            val lost = moved(stale(), away)
            val clean = UpdateModel(storedEmployees(1, home).single())
            shouldThrow<StaleRecordException> { module.persisting().write(listOf(lost, clean)) }
                .modelIds shouldBe setOf(lost.id)
        }
    }

    context("a write eva does not know") {

        test("runs alone when it sends two statements: the second does not see the writes behind it") {
            val (from, to) = List(2) { storedDept() }
            val seen = mutableListOf<Int>()
            val counting = object : EmployeeRepository(module.queryExecutor, module.dslContext) {
                override suspend fun <ME : Employee> add(context: TransactionalContext, model: ME): ME =
                    super.add(context, model).also { seen += findByDepartment(to.id()).size }
            }
            val persisting = module.persisting(employees = counting)
            val behind = storedEmployees(3, from)
            persisting.write(listOf(AddModel(hired(to, unique()))) + behind.map { moved(it, to) })
            seen shouldBe listOf(1)
        }

        test("does not start after a lost race, nor before the writes in front of it are answered") {
            val (from, to) = List(2) { storedDept() }
            val started = mutableListOf<Int>()
            val counting = object : EmployeeRepository(module.queryExecutor, module.dslContext) {
                override suspend fun <ME : Employee> add(context: TransactionalContext, model: ME): ME {
                    started += findByDepartment(to.id()).size
                    return super.add(context, model)
                }
            }
            val persisting = module.persisting(employees = counting)
            val (moving, lost) = storedEmployees(2, from)
            persisting.write(listOf(moved(moving, to), AddModel(hired(from, unique()))))
            started shouldBe listOf(1)
            setup.persisting().write(listOf(moved(lost, to)))
            shouldThrow<StaleRecordException> {
                persisting.write(listOf(moved(lost, to), AddModel(hired(from, unique()))))
            }
            started shouldHaveSize 1
        }

        test("can catch a lost race and go on in the transaction") {
            val (from, to) = List(2) { storedDept() }
            val forgiving = object : EmployeeRepository(module.queryExecutor, module.dslContext) {
                override suspend fun <ME : Employee> update(context: TransactionalContext, model: ME): ME = try {
                    super.update(context, model)
                } catch (_: StaleRecordException) {
                    @Suppress("UNCHECKED_CAST")
                    find(model.id()) as ME
                }
            }
            val read = storedEmployees(1, from).single()
            setup.persisting().write(listOf(moved(read, to)))
            val hire = hired(from, unique())
            module.persisting(employees = forgiving).write(listOf(moved(read, to), AddModel(hire)))
            departmentOf(hire) shouldBe from.id()
        }

        test("runs alone when a wrapped executor adds a statement to it") {
            val (from, to) = List(2) { storedDept() }
            val seen = mutableListOf<Int>()
            val wrapped = object : QueryExecutor by module.queryExecutor {
                override suspend fun <RIN : Record, ROUT : Record> executeStore(
                    dslContext: DSLContext,
                    jooqQuery: StoreQuery<RIN>,
                    table: Table<ROUT>,
                    returning: Collection<Field<*>>?,
                ): List<ROUT> = module.queryExecutor.executeStore(dslContext, jooqQuery, table, returning).also {
                    seen += module.employeeRepo.findByDepartment(to.id()).size
                }
            }
            val moving = storedEmployees(3, from)
            module.persisting(executor = wrapped).write(moving.map { moved(it, to) })
            seen shouldBe listOf(1, 2, 3)
        }

        test("keeps the rows of a chain in order when it is the event repository") {
            val home = storedDept()
            val own = JooqEventRepository(module.queryExecutor, module.dslContext)
            val looksUpFirst = object : EventRepository {
                override suspend fun add(uowEvent: UowEvent) {
                    if (uowEvent.uowName.toString() == "First") module.employeeRepo.findByDepartment(home.id())
                    own.add(uowEvent)
                }
            }
            listOf(own, looksUpFirst).forEach { events ->
                val rows = listOf("First", "Second", "Third").map { name ->
                    PersistedRow(UowEvent.Id.random(), name, Params("x"), listOf())
                }
                module.persisting(events = events).persist(
                    rows = rows,
                    principal = TestPrincipal,
                    modelChanges = listOf(AddModel(hired(home, unique()))),
                    entityChanges = listOf(),
                    now = module.now,
                    persistOrder = PersistOrder.Registration,
                    connectionMode = REQUIRE_NEW,
                )
                val table = DSL.table(DSL.name("events", "uow_events"))
                val id = DSL.field(DSL.name("id"), java.util.UUID::class.java)
                val inOrder = module.dslContext.select(id).from(table).where(id.`in`(rows.map { it.id.uuidValue() }))
                    .orderBy(DSL.field(DSL.name("incremental_query_id")))
                module.queryExecutor.executeSelect(module.dslContext, inOrder, inOrder.asTable())
                    .map { it.value1() } shouldBe rows.map { it.id.uuidValue() }
            }
        }
    }

    ExecutorType.entries.forEach { executor ->
        test("the events of a unit of work are stored after its row and in registration order, on $executor") {
            val home = storedDept()
            val (uowEvent) = moduleOn(executor, database, 1).persisting().persist(
                uowName = "Events",
                params = Params("x"),
                principal = TestPrincipal,
                modelChanges = List(3) { AddModel(hired(home, unique())) },
                entityChanges = listOf(),
                now = setup.now,
                persistOrder = PersistOrder.Registration,
                connectionMode = REQUIRE_NEW,
            )
            val stored = connection().use { connection ->
                val rows = connection.createStatement().executeQuery(
                    """
                    SELECT m.id, u.inserted_at <= m.inserted_at
                    FROM events.uow_events u JOIN events.model_events m ON m.uow_id = u.id
                    WHERE u.id = '${uowEvent.id.uuidValue()}'
                    ORDER BY m.incremental_query_id
                    """,
                )
                generateSequence { if (rows.next()) rows.getString(1) to rows.getBoolean(2) else null }.toList()
            }
            stored shouldBe uowEvent.modelEvents.map { (id, _) -> id.uuidValue().toString() to true }
        }
    }

    test("a write that fails before it is sent keeps those behind it from being sent") {
        val home = storedDept()
        val (clean, behind) = storedEmployees(2, home)
        PostgresProxy(database.host(), database.port()).use { proxy ->
            val proxied = moduleOn(ExecutorType.VERTX, DbNodeAddress("127.0.0.1", proxy.port), 1).persisting()
            val requests = proxy.recording(oneWay = Duration.ZERO) {
                shouldThrow<IllegalArgumentException> {
                    proxied.write(listOf(UpdateModel(clean), moved(behind, storedDept())))
                }.message shouldBe "Can update only dirty model"
            }
            requests.flatMap { it.statements }.filter { EMPLOYEES.name in it }.shouldBeEmpty()
        }
    }

    test("a caller that gives up leaves nothing written and the connection usable") {
        val (from, to) = List(2) { storedDept() }
        val (first, held, third) = storedEmployees(3, from)
        val writing = CoroutineScope(Dispatchers.Default).async(start = CoroutineStart.LAZY) {
            module.persisting().write(listOf(moved(first, to), moved(held, to), moved(third, to)))
        }
        holding(held) {
            writing.start()
            somebodyWaitsForALock()
            writing.cancel()
        }
        writing.join()
        listOf(first, held, third).map { departmentOf(it) } shouldBe List(3) { from.id() }
        module.persisting().write(listOf(moved(first, to))) shouldHaveSize 1
    }
})
