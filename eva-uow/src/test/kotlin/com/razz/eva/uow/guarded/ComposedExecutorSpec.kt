package com.razz.eva.uow.guarded

import com.razz.eva.domain.Department
import com.razz.eva.domain.Department.OrphanedDepartment
import com.razz.eva.domain.Department.OwnedDepartment
import com.razz.eva.domain.DepartmentEvent.OrphanedDepartmentCreated
import com.razz.eva.domain.DepartmentId
import com.razz.eva.domain.DepartmentId.Companion.randomDepartmentId
import com.razz.eva.domain.DeptAggregate
import com.razz.eva.domain.Employee
import com.razz.eva.domain.EmployeeEvent.DepartmentChanged
import com.razz.eva.domain.EmployeeId
import com.razz.eva.domain.EmployeeId.Companion.randomEmployeeId
import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelState.NewState.Companion.newState
import com.razz.eva.domain.ModelState.PersistentState.Companion.persistentState
import com.razz.eva.domain.Ration.BUBALEH
import com.razz.eva.domain.Version.Companion.V1
import com.razz.eva.domain.Version.Companion.version
import com.razz.eva.IdempotencyKey.Companion.idempotencyKey
import com.razz.eva.events.EventPublisher
import com.razz.eva.events.UowEvent
import com.razz.eva.events.UowEvent.UowName
import com.razz.eva.persistence.PersistenceException
import com.razz.eva.persistence.PersistenceException.ModelRecordConstraintViolationException
import com.razz.eva.persistence.PersistenceException.StaleRecordException
import com.razz.eva.persistence.PersistenceException.UniqueModelRecordViolationException
import com.razz.eva.persistence.PersistenceException.UniqueUowEventRecordViolationException
import com.razz.eva.persistence.PrimaryConnectionRequiredFlag
import com.razz.eva.persistence.WithCtxConnectionTransactionManager
import com.razz.eva.repository.EntityRepos
import com.razz.eva.repository.EventRepository
import com.razz.eva.repository.ModelRepos
import com.razz.eva.repository.ModelRepository
import com.razz.eva.repository.hasRepo
import com.razz.eva.test.tracing.OpenTelemetryTestConfiguration
import com.razz.eva.uow.BaseUnitOfWork.Configuration
import com.razz.eva.uow.Clocks.fixedUTC
import com.razz.eva.uow.Clocks.millisUTC
import com.razz.eva.uow.ExecutionContext
import com.razz.eva.uow.InstantiationContext
import com.razz.eva.uow.OtelAttributes
import com.razz.eva.uow.PersistOrder
import com.razz.eva.uow.Persisting
import com.razz.eva.uow.Retry.StaleRecordFixedRetry
import com.razz.eva.uow.Retry.UniqueViolationFixedRetry
import com.razz.eva.uow.TestPrincipal
import com.razz.eva.uow.UnitOfWorkExecutor
import com.razz.eva.uow.UowParams
import com.razz.eva.uow.WriteTxScope
import com.razz.eva.uow.guarded.Fixtures.department
import com.razz.eva.uow.guarded.Fixtures.employee
import com.razz.eva.uow.guarded.Fixtures.proof
import com.razz.eva.uow.guarded.Proven.Companion.proven
import com.razz.eva.uow.params.kotlinx.KotlinxParamsSerializer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import kotlinx.coroutines.currentCoroutineContext
import java.time.Duration.ofMillis
import kotlin.reflect.KClass

/** A chain of guarded units of work run by the executor: one write, a row per unit, and a retry of the whole chain. */
class ComposedExecutorSpec : FunSpec({

    val clock = fixedUTC(millisUTC().instant())
    val home = department("Home")
    val away = department("Away")
    val employees = mockk<ModelRepository<EmployeeId, Employee>>()
    val departments = mockk<ModelRepository<DepartmentId, Department<*>>>()
    val aggregates = mockk<ModelRepository<DepartmentId, DeptAggregate<*>>>()
    val events = mutableListOf<UowEvent>()
    val pending = mutableListOf<UowEvent>()
    val published = mutableListOf<UowEvent>()
    var publishing: (UowEvent) -> Unit = {}
    var refusing: (UowEvent) -> Unit = {}
    var transactions = 0
    val serializer = KotlinxParamsSerializer()
    val metricReader = InMemoryMetricReader.create()
    val spanExporter = InMemorySpanExporter.create()
    val uowx = UnitOfWorkExecutor(
        listOf(),
        Persisting(
            // a row is stored only when its transaction commits
            transactionManager = WithCtxConnectionTransactionManager(
                beforeTxn = { transactions++ },
                afterTxn = { _, _ ->
                    events += pending
                    pending.clear()
                },
                afterFailedTransaction = { pending.clear() },
            ),
            modelRepos = ModelRepos(
                Employee::class hasRepo employees,
                Department::class hasRepo departments,
                DeptAggregate::class hasRepo aggregates,
            ),
            entityRepos = EntityRepos(),
            eventRepository = object : EventRepository {
                override suspend fun add(uowEvent: UowEvent) {
                    refusing(uowEvent)
                    pending += uowEvent
                }
            },
            eventPublisher = object : EventPublisher {
                override suspend fun publish(uowEvent: UowEvent) {
                    publishing(uowEvent)
                    published += uowEvent
                }
            },
            paramsSerializer = serializer,
        ),
        clock,
        OpenTelemetryTestConfiguration.create(spanExporter = spanExporter, metricReader = metricReader),
    )
    val retrying = StaleRecordFixedRetry(1, ofMillis(0))
    val stale = { e: Model<*, *> -> StaleRecordException(setOf(e.id()), "employees") }

    beforeTest {
        clearMocks(employees, departments, aggregates)
        coEvery { employees.update(any(), any<Employee>()) } answers { secondArg() }
        coEvery { employees.update(any(), any<List<Employee>>()) } answers { secondArg() }
        coEvery { employees.touch(any(), any<Employee>()) } answers { secondArg() }
        coEvery { departments.update(any(), any<Department<*>>()) } answers { secondArg() }
        coEvery { departments.update(any(), any<List<Department<*>>>()) } answers { secondArg() }
        coEvery { departments.add(any(), any<Department<*>>()) } answers { secondArg() }
        coEvery { departments.add(any(), any<List<Department<*>>>()) } answers { secondArg() }
        coEvery { departments.touch(any(), any<Department<*>>()) } answers { secondArg() }
        coEvery { aggregates.update(any(), any<DeptAggregate<*>>()) } answers { secondArg() }
        events.clear()
        published.clear()
        publishing = {}
        refusing = {}
        transactions = 0
    }

    // A guarded unit of a chain: [body] writes, under the application's one Guarding unless the test gives another,
    // and [failed] answers when the write fails.
    fun <PARAMS : UowParams<PARAMS>> unitOf(
        name: String,
        configuration: Configuration,
        guarding: Guarding,
        unguarded: Set<KClass<out Model<*, *>>>,
        failed: suspend (PARAMS, PersistenceException) -> Any,
        body: suspend GuardedChangesDsl<TestProof<*>>.(PARAMS) -> Any,
    ) = { ctx: ExecutionContext ->
        object : GuardedUnitOfWork<TestPrincipal, TestProof<*>, PARAMS, Any>(ctx, configuration, guarding, unguarded) {
            override fun name() = name
            override suspend fun tryPerform(principal: TestPrincipal, params: PARAMS) = changes { body(params) }
            override suspend fun onFailure(attempt: FailedAttempt, params: PARAMS, ex: PersistenceException) =
                failed(params, ex)
        }
    }
    val unguardedTypes = setOf(Department::class, DeptAggregate::class)
    fun unit(
        name: String,
        configuration: Configuration = Configuration.default(),
        guarding: Guarding = EmployeesGuarded,
        unguarded: Set<KClass<out Model<*, *>>> = unguardedTypes,
        body: suspend GuardedChangesDsl<TestProof<*>>.(StepParams) -> Any,
    ) = unitOf(name, configuration, guarding, unguarded, { _, _ -> "answered by $name" }, body)
    fun keyed(
        name: String,
        failed: suspend (KeyedStepParams, PersistenceException) -> Any = { _, _ -> "answered by $name" },
        body: suspend GuardedChangesDsl<TestProof<*>>.(KeyedStepParams) -> Any,
    ) = unitOf(name, Configuration.default(), EmployeesGuarded, unguardedTypes, failed, body)
    fun moves(name: String, configuration: Configuration = Configuration.default()) =
        unit(name, configuration) { p -> update(checkNotNull(p.employee).model()) { changeDepartment(away) } }
    fun InstantiationContext.proving(target: Employee, reloaded: Employee = target) =
        StepParams(proven(proof(target)) { reloaded })
    fun InstantiationContext.provingKeyed(target: Employee, key: String) =
        KeyedStepParams(proven(proof(target)) { target }, idempotencyKey(key))
    fun at(version: Long, e: Employee) =
        Employee(e.id(), e.name, e.departmentId, e.email, e.ration, persistentState(version(version), null))
    fun refusedBy(who: String, model: Model<*, *>) = "$who may not read or register ${model.id().stringValue()}: an " +
        "earlier unit of this chain changed it. A chain decides and writes each guarded model in one unit: write it " +
        "in the unit that changed it"
    fun noWrites() {
        coVerify(exactly = 0) { employees.update(any(), any<Employee>()) }
        coVerify(exactly = 0) { employees.update(any(), any<List<Employee>>()) }
        coVerify(exactly = 0) { employees.touch(any(), any<Employee>()) }
        coVerify(exactly = 0) { departments.update(any(), any<Department<*>>()) }
        coVerify(exactly = 0) { departments.touch(any(), any<Department<*>>()) }
        events shouldBe listOf()
    }
    fun counted(metric: String, uowName: String): Long = metricReader.collectAllMetrics()
        .filter { it.name == metric }
        .flatMap { it.longSumData.points }
        .filter { it.attributes.get(AttributeKey.stringKey("uow.name")) == uowName }
        .sumOf { it.value }

    context("one write") {
        test("two units write two rows in one transaction, in run order, each as execute writes its unit's row") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val built = mutableListOf<StepParams>()
            val (first, second) = uowx.compose(TestPrincipal, null)
                .then(moves("First")) { proving(x).also { built += it } }
                .then(moves("Second")) { proving(y).also { built += it } }
                .execute()
            transactions shouldBe 1
            events.map { it.uowName } shouldBe listOf(UowName("First"), UowName("Second"))
            events.map { it.params } shouldBe built.map { serializer.serialize(it) }
            events.map { it.idempotencyKey } shouldBe listOf(null, null)
            events.map { row -> row.modelEvents.map { it.second } } shouldBe listOf(
                listOf(DepartmentChanged(x.id(), home.id(), away.id())),
                listOf(DepartmentChanged(y.id(), home.id(), away.id())),
            )
            events.map { it.principal } shouldBe listOf(TestPrincipal, TestPrincipal)
            events.map { it.occurredAt }.distinct().size shouldBe 1
            events.map { it.id }.distinct().size shouldBe 2
            published shouldBe events
            (first as Employee).id() shouldBe x.id()
            (second as Employee).id() shouldBe y.id()
            coVerify(exactly = 2) { employees.update(any(), any<Employee>()) }
        }

        test("a unit that only keeps or touches a model writes and publishes a row with no events") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            uowx.compose(TestPrincipal, null)
                .then(unit("Keeps") { p -> notChanged(checkNotNull(p.employee).model()) }) { proving(x) }
                .then(unit("Touches") { p -> touch(checkNotNull(p.employee).model()) }) { proving(y) }
                .then(moves("Moves")) { proving(employee(department = home.id())) }
                .execute()
            events.map { it.uowName.toString() to it.modelEvents.size } shouldBe listOf(
                "Keeps" to 0, "Touches" to 0, "Moves" to 1,
            )
            published shouldBe events
        }

        test("the rows are published in run order after the commit; a publish that throws stops the rest") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val z = employee(department = home.id())
            publishing = { if (it.uowName == UowName("Second")) throw IllegalStateException("broker down") }
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, null)
                    .then(moves("First")) { proving(x) }
                    .then(moves("Second")) { proving(y) }
                    .then(moves("Third")) { proving(z) }
                    .execute()
            }.message shouldBe "broker down"
            events.map { it.uowName.toString() } shouldBe listOf("First", "Second", "Third")
            published shouldBe listOf(events[0])
        }

        test("an explicit name goes on the span and the timer, and each row carries its own unit's name") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            uowx.compose(TestPrincipal, null, "Named")
                .then(moves("NamedFirst")) { proving(x) }
                .then(moves("NamedSecond")) { proving(y) }
                .execute()
            events.map { it.uowName } shouldBe listOf(UowName("NamedFirst"), UowName("NamedSecond"))
            spanExporter.finishedSpanItems.count { it.name == "Named" } shouldBe 1
            for (timer in listOf("uow.timer", "uow.persist.timer")) {
                val points = metricReader.collectAllMetrics()
                    .filter { it.name == timer }
                    .flatMap { it.histogramData.points }
                points.filter { it.attributes.get(AttributeKey.stringKey("uow.name")) == "Named" }
                    .sumOf { it.count } shouldBe 1
                val units = listOf("NamedFirst", "NamedSecond")
                points.count { it.attributes.get(AttributeKey.stringKey("uow.name")) in units } shouldBe 0
            }
        }

        test("each unit's span names its row; a one-unit chain names its row on the chain's span, as execute does") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val uowId = AttributeKey.stringKey(OtelAttributes.UOW_ID)
            spanExporter.reset()
            uowx.compose(TestPrincipal, null, "Spanned")
                .then(moves("SpannedFirst")) { proving(x) }
                .then(moves("SpannedSecond")) { proving(y) }
                .execute()
            val spans = spanExporter.finishedSpanItems
            spans.single { it.name == "Spanned" }.attributes.get(uowId) shouldBe null
            val unitSpans = spans.filter { it.name.startsWith("Spanned") && it.name != "Spanned" }
            unitSpans.mapNotNull { it.attributes.get(uowId) } shouldBe events.map { it.id.toString() }
            events.clear()
            spanExporter.reset()
            uowx.compose(TestPrincipal, null, "Alone").then(moves("AloneFirst")) { proving(x) }.execute()
            val alone = spanExporter.finishedSpanItems
            alone.single { it.name == "Alone" }.attributes.get(uowId) shouldBe events.single().id.toString()
            alone.single { it.name == "AloneFirst-perform" }.attributes.get(uowId) shouldBe null
        }

        test("the model.event counter counts each unit's own events once, under its own name, through a retry") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            coEvery { employees.update(any(), any<Employee>()) } throws stale(x) andThenAnswer { secondArg() }
            uowx.compose(TestPrincipal, retrying, "Counted")
                .then(moves("CountedFirst")) { proving(x) }
                .then(moves("CountedSecond")) { proving(y) }
                .execute()
            counted("model.event", "Counted") shouldBe 0
            counted("model.event", "CountedFirst") shouldBe 1
            counted("model.event", "CountedSecond") shouldBe 1
        }

        test("an empty thenEach runs no unit: the chain writes the first step only, and the step's result is empty") {
            val x = employee(department = home.id())
            val (first, none) = uowx.compose(TestPrincipal, null)
                .then(moves("First")) { proving(x) }
                .thenEach({ listOf<Employee>() }, moves("Each")) { e -> proving(e) }
                .execute()
            (first as Employee).id() shouldBe x.id()
            none shouldBe listOf()
            events.single().params shouldBe
                "{\"employee\":{\"action\":\"test.write\",\"target\":\"${x.id().stringValue()}\"}}"
        }
    }

    context("every attempt reads from the primary and decides again") {
        test("items and every params lambda run under the primary connection flag") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val flagged = mutableListOf<Boolean>()
            suspend fun seen() = flagged.add(currentCoroutineContext()[PrimaryConnectionRequiredFlag] != null)
            seen()
            uowx.compose(TestPrincipal, null)
                .then(moves("First")) { seen().let { proving(x) } }
                .thenEach({ seen().let { listOf(y) } }, moves("Each")) { e -> seen().let { proving(e) } }
                .execute()
            flagged shouldBe listOf(false, true, true, true)
        }

        test("a retry lists the items again, wraps a proof first wrapped there, and writes the item it listed") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val z = employee(department = home.id())
            var listings = 0
            val written = mutableListOf<EmployeeId>()
            coEvery { employees.update(any(), any<Employee>()) } throws stale(x) andThenAnswer {
                secondArg<Employee>().also { written += it.id() }
            }
            val (_, each) = uowx.compose(TestPrincipal, retrying)
                .then(moves("First")) { proving(x) }
                .thenEach({ if (listings++ == 0) listOf(y) else listOf(y, z) }, moves("Each")) { e -> proving(e) }
                .execute()
            listings shouldBe 2
            written shouldBe listOf(x.id(), y.id(), z.id())
            each.map { (it as Employee).id() } shouldBe listOf(y.id(), z.id())
        }

        test("on a retry the first step's proof reloads, and checkAgain runs on what it reloaded") {
            val x = employee(department = home.id())
            val reloaded = employee(id = x.id(), department = home.id())
            val proof = proof(x)
            coEvery { employees.update(any(), any<Employee>()) } throws stale(x) andThenAnswer { secondArg() }
            uowx.compose(TestPrincipal, retrying)
                .then(moves("First")) { StepParams(proven(proof) { reloaded }) }
                .execute()
            proof.checkedAgain shouldBe listOf(reloaded)
        }

        test("when the retries run out, a one-unit chain answers from its unit's onFailure, as execute does") {
            val x = employee(department = home.id())
            coEvery { employees.update(any(), any<Employee>()) } throws stale(x)
            uowx.compose(TestPrincipal, retrying).then(moves("First")) { proving(x) }.execute() shouldBe
                "answered by First"
            coVerify(exactly = 2) { employees.update(any(), any<Employee>()) }
            events shouldBe listOf()
        }
    }

    context("the results of earlier steps") {
        test("later params and items lambdas get them as the blocks of that attempt returned them") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val z = employee(department = home.id())
            var attempts = 0
            val seen = mutableListOf<Any?>()
            coEvery { employees.update(any(), any<Employee>()) } throws stale(x) andThenAnswer { secondArg() }
            uowx.compose(TestPrincipal, retrying)
                .then(unit("Counts") { p ->
                    attempts += 1
                    update(checkNotNull(p.employee).model()) { changeDepartment(away) }
                    "attempt $attempts"
                }) { proving(x) }
                .then(unit("Sees") { p -> notChanged(checkNotNull(p.employee).model()); "seen" }) { earlier ->
                    seen += earlier
                    proving(y)
                }
                .thenEach({ earlier -> seen += earlier; listOf(z) }, moves("Each")) { e -> proving(e) }
                .execute()
            seen shouldBe listOf("attempt 1", "attempt 1" to "seen", "attempt 2", "attempt 2" to "seen")
        }

        test("each lambda runs once per attempt, in step order, after the blocks of the steps before it") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val z = employee(department = home.id())
            val w = employee(department = home.id())
            val label = mapOf(x.id() to "x", y.id() to "y", z.id() to "z", w.id() to "w")
            val calls = mutableListOf<String>()
            var firstRuns = 0
            var stored = ""
            fun recorded(name: String) = unit(name) { p ->
                val e = checkNotNull(p.employee).model()
                calls += "block $name ${label.getValue(e.id())}"
                update(e) { changeDepartment(away) }
            }
            coEvery { employees.update(any(), any<Employee>()) } throws stale(x) andThenAnswer { secondArg() }
            uowx.compose(TestPrincipal, retrying)
                .then(recorded("First")) {
                    firstRuns += 1
                    stored = "stored $firstRuns"
                    calls += "params First"
                    proving(x)
                }
                .thenEach({ calls += "items"; listOf(y, z) }, recorded("Each")) { e ->
                    calls += "params Each ${label.getValue(e.id())}"
                    proving(e)
                }
                .then(recorded("Last")) {
                    calls += "params Last sees $stored"
                    proving(w)
                }
                .execute()
            fun attempt(n: Int) = listOf(
                "params First", "block First x", "items", "params Each y", "block Each y", "params Each z",
                "block Each z", "params Last sees stored $n", "block Last w",
            )
            calls shouldBe attempt(1) + attempt(2)
        }

        test("a model in them is the instance the block returned, not the one the write returns") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val written = employee(id = x.id(), department = away.id())
            coEvery { employees.update(any(), match<Employee> { it.id() == x.id() }) } returns written
            var seen: Any? = null
            val (moved, _) = uowx.compose(TestPrincipal, null)
                .then(moves("Moves")) { proving(x) }
                .then(moves("Next")) { earlier -> seen = earlier; proving(y) }
                .execute()
            moved shouldBeSameInstanceAs written
            (seen as Employee).id() shouldBe x.id()
            (seen as Employee).departmentId shouldBe away.id()
            (seen === written) shouldBe false
        }
    }

    context("a failed write: the unit that owns it answers") {
        val rowTaken = { row: UowEvent ->
            UniqueUowEventRecordViolationException(
                row.id.uuidValue(), row.uowName.toString(), row.idempotencyKey, "idx",
            )
        }
        val modelTaken = { model: Model<*, *> -> UniqueModelRecordViolationException(model.id(), "departments", "u") }
        fun refuseKeys(vararg keys: String) {
            refusing = { row -> if (row.idempotencyKey in keys.map { idempotencyKey(it) }) throw rowTaken(row) }
        }
        fun keyedMoves(name: String) =
            keyed(name) { p -> update(checkNotNull(p.employee).model()) { changeDepartment(away) } }
        fun exceptionsCounted(uowName: String, willRetry: Boolean): Long = metricReader.collectAllMetrics()
            .filter { it.name == "uow.persistence_exception" }
            .flatMap { it.longSumData.points }
            .filter { it.attributes.get(AttributeKey.stringKey("uow.name")) == uowName }
            .filter { it.attributes.get(AttributeKey.booleanKey("will_retry")) == willRetry }
            .sumOf { it.value }

        test("a row stored already drops its unit, whose onFailure answers, and the others write in a fresh attempt") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val z = employee(department = home.id())
            val proofOfX = proof(x)
            var updates = 0
            coEvery { employees.update(any(), any<Employee>()) } answers {
                updates += 1
                if (updates == 4) throw stale(x)
                secondArg()
            }
            refuseKeys("b")
            val (ab, c) = uowx.compose(TestPrincipal, retrying)
                .then(keyedMoves("A")) { KeyedStepParams(proven(proofOfX) { x }, idempotencyKey("a")) }
                .then(keyedMoves("B")) { provingKeyed(y, "b") }
                .then(keyedMoves("C")) { provingKeyed(z, "c") }
                .execute()
            (ab.first as Employee).id() shouldBe x.id()
            ab.second shouldBe "answered by B"
            (c as Employee).id() shouldBe z.id()
            updates shouldBe 6
            proofOfX.checkedAgain.size shouldBe 2
            events.map { it.uowName.toString() } shouldBe listOf("A", "C")
            published shouldBe events
            exceptionsCounted("B", false) shouldBe 1
            exceptionsCounted("A", true) shouldBe 1
        }

        test("a row is told from a row of the same unit name by its id") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            refuseKeys("y")
            var listings = 0
            val (_, each) = uowx.compose(TestPrincipal, null)
                .then(moves("First")) { proving(employee(department = home.id())) }
                .thenEach({ listings += 1; listOf(x, y) }, keyedMoves("Each")) { e ->
                    provingKeyed(e, if (e === x) "x" else "y")
                }
                .execute()
            listings shouldBe 2
            (each[0] as Employee).id() shouldBe x.id()
            each[1] shouldBe "answered by Each"
            events.map { it.uowName.toString() to it.idempotencyKey } shouldBe listOf(
                "First" to null, "Each" to idempotencyKey("x"),
            )
        }

        test("a keyed unit whose model the write found taken answers, and is not run again") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val taken = Department.newDepartment("Taken", randomEmployeeId(), 1, BUBALEH)
            coEvery { departments.add(any(), any<Department<*>>()) } throws modelTaken(taken)
            var blocks = 0
            val (firstAndAdds, _) = uowx.compose(TestPrincipal, null)
                .then(moves("First")) { proving(x) }
                .then(keyed("Adds") { add(taken).also { blocks += 1 } }) {
                    KeyedStepParams(null, idempotencyKey("adds"))
                }
                .then(moves("Last")) { proving(y) }
                .execute()
            firstAndAdds.second shouldBe "answered by Adds"
            blocks shouldBe 1
            events.map { it.uowName.toString() } shouldBe listOf("First", "Last")
        }

        test("an unkeyed then step that owns the failure is dropped by its place, and not even built again") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val taken = Department.newDepartment("Taken", randomEmployeeId(), 1, BUBALEH)
            coEvery { departments.add(any(), any<Department<*>>()) } throws modelTaken(taken)
            var built = 0
            var lambdas = 0
            val adds = unit("Adds") { add(taken) }
            val (firstAndAdds, _) = uowx.compose(TestPrincipal, null)
                .then(moves("First")) { proving(x) }
                .then({ ctx: ExecutionContext -> built += 1; adds(ctx) }) { lambdas += 1; StepParams(null) }
                .then(moves("Last")) { proving(y) }
                .execute()
            firstAndAdds.second shouldBe "answered by Adds"
            built shouldBe 1
            lambdas shouldBe 1
            events.map { it.uowName.toString() } shouldBe listOf("First", "Last")
        }

        // A unit whose onFailure records that it was asked, and answers with its name.
        fun asked(
            name: String,
            log: MutableList<String>,
            body: suspend GuardedChangesDsl<TestProof<*>>.(StepParams) -> Any,
        ) = unitOf(name, Configuration.default(), EmployeesGuarded, unguardedTypes, { _, _ -> log += name; name }, body)

        test("a model one unit kept or touched and a later unit changed belongs to the later unit") {
            val dept: Department<*> = department("Shared")
            val x = employee(department = home.id())
            val firsts = listOf<suspend GuardedChangesDsl<TestProof<*>>.(StepParams) -> Any>(
                { notChanged(dept) },
                { touch(dept) },
            )
            for (first in firsts) {
                val asked = mutableListOf<String>()
                coEvery { departments.update(any(), any<Department<*>>()) } throws modelTaken(dept)
                val (kept, renamed) = uowx.compose(TestPrincipal, null)
                    .then(asked("Keeps", asked, first)) { StepParams(null) }
                    .then(asked("Renames", asked) { update(dept) { rename("Taken") } }) { StepParams(null) }
                    .execute()
                asked shouldBe listOf("Renames")
                kept shouldBeSameInstanceAs dept
                renamed shouldBe "Renames"
            }
            val asked = mutableListOf<String>()
            coEvery { employees.update(any(), any<Employee>()) } throws modelTaken(x)
            uowx.compose(TestPrincipal, null)
                .then(asked("KeepsProven", asked) { p -> notChanged(checkNotNull(p.employee).model()) }) { proving(x) }
                .then(asked("MovesProven", asked) { p ->
                    update(checkNotNull(p.employee).model()) { changeDepartment(away) }
                }) { proving(x) }
                .execute()
            asked shouldBe listOf("MovesProven")
        }

        test("a model two units changed belongs to neither: the failure is rethrown, and no onFailure runs") {
            val dept: Department<*> = department("Shared")
            val asked = mutableListOf<String>()
            coEvery { departments.update(any(), any<Department<*>>()) } throws modelTaken(dept)
            shouldThrow<UniqueModelRecordViolationException> {
                uowx.compose(TestPrincipal, null)
                    .then(asked("RenamesFirst", asked) { update(dept) { rename("First") } }) { StepParams(null) }
                    .then(asked("RenamesAgain", asked) { p ->
                        val held = roundtrip { lookup -> lookup(dept) }
                        update(held) { rename("Taken") }
                    }) { StepParams(null) }
                    .execute()
            }
            asked shouldBe listOf()
        }

        test("a thenEach item that owns the failure has no place to be found again: rethrown, no onFailure runs") {
            val x = employee(department = home.id())
            val taken = Department.newDepartment("Taken", randomEmployeeId(), 1, BUBALEH)
            val asked = mutableListOf<String>()
            coEvery { departments.add(any(), any<Department<*>>()) } throws modelTaken(taken)
            shouldThrow<UniqueModelRecordViolationException> {
                uowx.compose(TestPrincipal, null, "Unanswered")
                    .then(moves("First")) { proving(x) }
                    .thenEach({ listOf(taken) }, asked("AddsEach", asked) { add(taken) }) { StepParams(null) }
                    .execute()
            }
            asked shouldBe listOf()
            exceptionsCounted("AddsEach", false) shouldBe 0
            exceptionsCounted("Unanswered", false) shouldBe 1
        }

        test("under Unspecified, a batch of one class and kind belongs to the one unit that writes into it") {
            val unspecified = Configuration(persistOrder = PersistOrder.Unspecified)
            val first = Department.newDepartment("First", randomEmployeeId(), 1, BUBALEH)
            val second = Department.newDepartment("Second", randomEmployeeId(), 1, BUBALEH)
            val renamed: Department<*> = department("Renamed")
            val adds = { name: String, dept: Department<*>, asked: MutableList<String> ->
                unitOf<StepParams>(
                    name, unspecified, EmployeesGuarded, unguardedTypes, { _, _ -> asked += name; name },
                ) { add(dept) }
            }
            // the repository names the batch's first model, though the second broke the index
            coEvery { departments.add(any(), any<List<Department<*>>>()) } throws modelTaken(first)
            val bothAdd = mutableListOf<String>()
            shouldThrow<UniqueModelRecordViolationException> {
                uowx.compose(TestPrincipal, null)
                    .then(adds("AddsFirst", first, bothAdd)) { StepParams(null) }
                    .then(adds("AddsSecond", second, bothAdd)) { StepParams(null) }
                    .execute()
            }
            bothAdd shouldBe listOf()
            coEvery { departments.add(any(), any<List<Department<*>>>()) } throws modelTaken(second)
            val oneAdds = mutableListOf<String>()
            val (_, answer) = uowx.compose(TestPrincipal, null)
                .then(unitOf<StepParams>("Renames", unspecified, EmployeesGuarded, unguardedTypes, { _, _ ->
                    oneAdds += "Renames"
                    "Renames"
                }) { update(renamed) { rename("Again") } }) { StepParams(null) }
                .then(adds("AddsSecond", second, oneAdds)) { StepParams(null) }
                .execute()
            oneAdds shouldBe listOf("AddsSecond")
            answer shouldBe "AddsSecond"
            events.map { it.uowName.toString() } shouldBe listOf("Renames")
            events.clear()
            coEvery { departments.add(any(), any<List<Department<*>>>()) } answers { secondArg() }
            coEvery {
                departments.add(any(), match<List<Department<*>>> { batch -> batch.any { it.id() == second.id() } })
            } throws modelTaken(second)
            val orphanId = randomDepartmentId()
            val orphan = OrphanedDepartment(
                orphanId, "Orphan", 1, BUBALEH, newState(OrphanedDepartmentCreated(orphanId, "Orphan", 1, BUBALEH)),
            )
            val otherClass = mutableListOf<String>()
            val (_, owned) = uowx.compose(TestPrincipal, null)
                .then(adds("AddsOrphan", orphan, otherClass)) { StepParams(null) }
                .then(adds("AddsSecond", second, otherClass)) { StepParams(null) }
                .execute()
            otherClass shouldBe listOf("AddsSecond")
            owned shouldBe "AddsSecond"
            events.map { it.uowName.toString() } shouldBe listOf("AddsOrphan")
        }

        test("a failure no unit owns is rethrown, and no onFailure runs") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val failures = listOf<PersistenceException>(
                stale(x),
                ModelRecordConstraintViolationException(x.id(), "employees", "check"),
            )
            for (failure in failures) {
                val asked = mutableListOf<String>()
                coEvery { employees.update(any(), any<Employee>()) } throws failure
                shouldThrow<PersistenceException> {
                    uowx.compose(TestPrincipal, retrying)
                        .then(asked("MovesX", asked) { p ->
                            update(checkNotNull(p.employee).model()) { changeDepartment(away) }
                        }) { proving(x) }
                        .then(asked("MovesY", asked) { p ->
                            update(checkNotNull(p.employee).model()) { changeDepartment(away) }
                        }) { proving(y) }
                        .execute()
                } shouldBeSameInstanceAs failure
                asked shouldBe listOf()
                shouldThrow<PersistenceException> {
                    uowx.compose(TestPrincipal, null)
                        .then(asked("MovesX", asked) { p ->
                            update(checkNotNull(p.employee).model()) { changeDepartment(away) }
                        }) { proving(x) }
                        .thenEach({ listOf<Employee>() }, moves("None")) { e -> proving(e) }
                        .execute()
                } shouldBeSameInstanceAs failure
                asked shouldBe listOf()
            }
            exceptionsCounted("MovesX", false) shouldBe 4
        }

        test("the chain's retry comes first; the owner answers once it has none left") {
            val taken = Department.newDepartment("Taken", randomEmployeeId(), 1, BUBALEH)
            val x = employee(department = home.id())
            coEvery { departments.add(any(), any<Department<*>>()) } throws modelTaken(taken)
            var blocks = 0
            val asked = mutableListOf<String>()
            val (_, answer) = uowx.compose(TestPrincipal, UniqueViolationFixedRetry(1, ofMillis(0)))
                .then(moves("First")) { proving(x) }
                .then(asked("Adds", asked) { blocks += 1; add(taken) }) { StepParams(null) }
                .execute()
            blocks shouldBe 2
            asked shouldBe listOf("Adds")
            answer shouldBe "Adds"
        }

        test("an owner whose onFailure throws ends the chain with that exception") {
            val x = employee(department = home.id())
            refuseKeys("b")
            var lambdas = 0
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, null)
                    .then(moves("First")) { lambdas += 1; proving(x) }
                    .then(keyed("B", { _, _ -> error("no answer") }) { notChanged(home) }) {
                        KeyedStepParams(null, idempotencyKey("b"))
                    }
                    .execute()
            }.message shouldBe "no answer"
            lambdas shouldBe 1
            events shouldBe listOf()
        }

        test("the owner's onFailure reads from the primary") {
            val x = employee(department = home.id())
            refuseKeys("b")
            var flagged: Boolean? = null
            uowx.compose(TestPrincipal, null)
                .then(moves("First")) { proving(x) }
                .then(keyed("B", { _, _ ->
                    flagged = currentCoroutineContext()[PrimaryConnectionRequiredFlag] != null
                    "answered"
                }) { notChanged(home) }) { KeyedStepParams(null, idempotencyKey("b")) }
                .execute()
            flagged shouldBe true
        }

        test("a keyed head another run stored: its answer lists the items, and an item stored already answers too") {
            val i1 = employee(department = home.id())
            val i2 = employee(department = home.id())
            refuseKeys("a", "i1")
            val head = keyed("Head", { _, _ -> "winner" }) { notChanged(home); "fresh" }
            val (answer, each) = uowx.compose(TestPrincipal, null)
                .then(head) { KeyedStepParams(null, idempotencyKey("a")) }
                .thenEach({ earlier -> if (earlier == "winner") listOf(i1, i2) else listOf() }, keyedMoves("Item")) {
                    provingKeyed(it, if (it === i1) "i1" else "i2")
                }
                .execute()
            answer shouldBe "winner"
            each[0] shouldBe "answered by Item"
            (each[1] as Employee).id() shouldBe i2.id()
            events.map { it.idempotencyKey } shouldBe listOf(idempotencyKey("i2"))
        }

        test("a unit dropped as many times as the attempt listed units: the next duplicate is rethrown unanswered") {
            val x = employee(department = home.id())
            var attempts = 0
            val asked = mutableListOf<String>()
            refusing = { row -> if (row.uowName == UowName("A")) throw rowTaken(row) }
            shouldThrow<UniqueUowEventRecordViolationException> {
                uowx.compose(TestPrincipal, null, "Bounded")
                    .then(keyed("A", { _, _ -> asked += "A"; "A" }) { notChanged(home) }) {
                        attempts += 1
                        KeyedStepParams(null, idempotencyKey("a$attempts"))
                    }
                    .then(moves("B")) { proving(x) }
                    .execute()
            }
            asked shouldBe listOf("A", "A")
            attempts shouldBe 3
            exceptionsCounted("A", false) shouldBe 2
            exceptionsCounted("Bounded", false) shouldBe 1
        }

        test("a run drops as many units as an attempt listed, more than the chain has steps") {
            val x = employee(department = home.id())
            val items = (1..3).map { employee(department = home.id()) }
            refuseKeys("i1", "i2", "i3")
            val (first, each) = uowx.compose(TestPrincipal, null)
                .then(moves("First")) { proving(x) }
                .thenEach({ items }, keyedMoves("Item")) { e -> provingKeyed(e, "i${items.indexOf(e) + 1}") }
                .execute()
            (first as Employee).id() shouldBe x.id()
            each shouldBe List(3) { "answered by Item" }
            events.map { it.uowName.toString() } shouldBe listOf("First")
        }

        test("when every unit was dropped, nothing is written and the chain returns their answers") {
            refuseKeys("a", "b")
            val (a, b) = uowx.compose(TestPrincipal, null)
                .then(keyed("A") { notChanged(home) }) { KeyedStepParams(null, idempotencyKey("a")) }
                .then(keyed("B") { notChanged(away) }) { KeyedStepParams(null, idempotencyKey("b")) }
                .execute()
            a shouldBe "answered by A"
            b shouldBe "answered by B"
            transactions shouldBe 2
            events shouldBe listOf()
        }
        test("ChainFailed: a failed chain of three units tells all three, with their params, and the instance thrown") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val z = employee(department = home.id())
            val failure = stale(y)
            coEvery { employees.update(any(), any<Employee>()) } throws failure
            val built = mutableListOf<StepParams>()
            fun chain() = uowx.compose(TestPrincipal, null)
                .then(moves("A")) { proving(x).also { built += it } }
                .then(moves("B")) { proving(y).also { built += it } }
                .then(moves("C")) { proving(z).also { built += it } }
            val told = mutableListOf<Pair<List<RanUnit>, Exception>>()
            val thrown = shouldThrow<StaleRecordException> { chain().execute { units, ex -> told += units to ex } }
            thrown shouldBeSameInstanceAs failure
            val (units, ex) = told.single()
            ex shouldBeSameInstanceAs thrown
            units.map { it.name } shouldBe listOf("A", "B", "C")
            units.map { it.params } shouldBe built
            units.zip(built).forEach { (unit, params) -> unit.params shouldBeSameInstanceAs params }
            shouldThrow<StaleRecordException> { chain().execute() } shouldBeSameInstanceAs failure
        }

        test("ChainFailed: a unit an earlier attempt dropped is not told, and neither is that attempt") {
            val x = employee(department = home.id())
            val z = employee(department = home.id())
            val failure = StaleRecordException(setOf(z.id()), "employees")
            val asked = mutableListOf<String>()
            refusing = { row ->
                if (row.idempotencyKey == idempotencyKey("b")) throw rowTaken(row)
                if (row.uowName == UowName("C")) throw failure
            }
            val told = mutableListOf<List<String>>()
            shouldThrow<StaleRecordException> {
                uowx.compose(TestPrincipal, null)
                    .then(moves("A")) { proving(x) }
                    .then(keyed("B", { _, _ -> asked += "B"; "B" }) { notChanged(home) }) {
                        KeyedStepParams(null, idempotencyKey("b"))
                    }
                    .then(moves("C")) { proving(z) }
                    .execute { units, _ -> told += units.map { it.name } }
            } shouldBeSameInstanceAs failure
            asked shouldBe listOf("B")
            told shouldBe listOf(listOf("A", "C"))
        }

        test("ChainFailed: after a retry only the last attempt's units are told") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val failure = stale(x)
            coEvery { employees.update(any(), any<Employee>()) } throws failure
            val built = mutableListOf<StepParams>()
            val told = mutableListOf<List<RanUnit>>()
            shouldThrow<StaleRecordException> {
                uowx.compose(TestPrincipal, retrying)
                    .then(moves("A")) { proving(x).also { built += it } }
                    .then(moves("B")) { proving(y).also { built += it } }
                    .execute { units, _ -> told += units }
            } shouldBeSameInstanceAs failure
            built.size shouldBe 4
            val units = told.single()
            units.map { it.name } shouldBe listOf("A", "B")
            units.zip(built.drop(2)).forEach { (unit, params) -> unit.params shouldBeSameInstanceAs params }
        }

        test("ChainFailed: a listener that throws leaves the chain's failure, with the listener's suppressed on it") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val failure = stale(x)
            coEvery { employees.update(any(), any<Employee>()) } throws failure
            val thrown = shouldThrow<StaleRecordException> {
                uowx.compose(TestPrincipal, null)
                    .then(moves("A")) { proving(x) }
                    .then(moves("B")) { proving(y) }
                    .execute { _, _ -> error("listener") }
            }
            thrown shouldBeSameInstanceAs failure
            thrown.suppressed.map { it.message } shouldBe listOf("listener")
        }

        test("ChainFailed: a chain that returns is not told, a failure an onFailure answered included") {
            val x = employee(department = home.id())
            refuseKeys("b")
            var told = 0
            uowx.compose(TestPrincipal, null).then(moves("A")) { proving(x) }.execute { _, _ -> told += 1 }
            val (_, b) = uowx.compose(TestPrincipal, null)
                .then(moves("A")) { proving(x) }
                .then(keyed("B") { notChanged(home) }) { KeyedStepParams(null, idempotencyKey("b")) }
                .execute { _, _ -> told += 1 }
            b shouldBe "answered by B"
            told shouldBe 0
        }

        test("ChainFailed: a unit is told once its block started; one whose params or items lambda threw is not") {
            val x = employee(department = home.id())
            val told = mutableListOf<List<String>>()
            val listener = ChainFailed { units, _ -> told += units.map { it.name } }
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, null)
                    .then(moves("A")) { proving(x) }
                    .then(moves("B")) { error("no params") }
                    .execute(listener)
            }.message shouldBe "no params"
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, null)
                    .then(moves("A")) { proving(x) }
                    .thenEach({ _ -> error("no items") }, moves("Each")) { e: Employee -> proving(e) }
                    .execute(listener)
            }.message shouldBe "no items"
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, null)
                    .then(moves("A")) { proving(x) }
                    .then(unit("Throws") { error("in the block") }) { StepParams(null) }
                    .then(moves("C")) { proving(employee(department = home.id())) }
                    .execute(listener)
            }.message shouldBe "in the block"
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, null)
                    .then(moves("A")) { error("first params") }
                    .execute(listener)
            }.message shouldBe "first params"
            told shouldBe listOf(listOf("A"), listOf("A"), listOf("A", "Throws"), listOf())
            noWrites()
        }
        test("all or nothing: an owned failure is rethrown, nothing written, no onFailure asked; the default answers") {
            val x = employee(department = home.id())
            refuseKeys("b")
            val asked = mutableListOf<String>()
            fun chain(composing: Composing<TestPrincipal>) = composing
                .then(moves("A")) { proving(x) }
                .then(keyed("B", { _, _ -> asked += "B"; "answered by B" }) { notChanged(home) }) {
                    KeyedStepParams(null, idempotencyKey("b"))
                }
            val told = mutableListOf<Pair<List<String>, Exception>>()
            val thrown = shouldThrow<UniqueUowEventRecordViolationException> {
                chain(uowx.compose(TestPrincipal, null).allOrNothing())
                    .execute { units, ex -> told += units.map { it.name } to ex }
            }
            asked shouldBe listOf()
            events shouldBe listOf()
            told.single().first shouldBe listOf("A", "B")
            told.single().second shouldBeSameInstanceAs thrown
            val (_, b) = chain(uowx.compose(TestPrincipal, null)).execute()
            b shouldBe "answered by B"
            asked shouldBe listOf("B")
            events.map { it.uowName.toString() } shouldBe listOf("A")
        }

        test("all or nothing: a one-unit chain's failure is rethrown after the retry, and its onFailure is not asked") {
            val x = employee(department = home.id())
            val failure = stale(x)
            coEvery { employees.update(any(), any<Employee>()) } throws failure
            val asked = mutableListOf<String>()
            var blocks = 0
            shouldThrow<StaleRecordException> {
                uowx.compose(TestPrincipal, retrying).allOrNothing()
                    .then(asked("Moves", asked) { p ->
                        blocks += 1
                        update(checkNotNull(p.employee).model()) { changeDepartment(away) }
                    }) { proving(x) }
                    .execute()
            } shouldBeSameInstanceAs failure
            blocks shouldBe 2
            asked shouldBe listOf()
        }
    }

    context("proofs") {
        test("a Proven an earlier step built is refused by the later step, and nothing is written") {
            val x = employee(department = home.id())
            var kept: StepParams? = null
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, null)
                    .then(unit("First") { p -> notChanged(checkNotNull(p.employee).model()) }) {
                        proving(x).also { kept = it }
                    }
                    .then(unit("Second") { p -> notChanged(checkNotNull(p.employee).model()) }) { checkNotNull(kept) }
                    .execute()
            }.message shouldBe "Second cannot read the Proven for ${x.id().stringValue()}: its params were built for " +
                "another unit of this chain. Build the Proven fields of each unit in the params lambda of its own " +
                "then or thenEach"
            noWrites()
        }

        test("a Proven an earlier attempt built is refused on the retry, before it writes again") {
            val x = employee(department = home.id())
            var kept: StepParams? = null
            coEvery { employees.update(any(), any<Employee>()) } throws stale(x)
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, retrying)
                    .then(moves("First")) { kept ?: proving(x).also { kept = it } }
                    .execute()
            }.message shouldBe "First cannot read the Proven for ${x.id().stringValue()}: its params were built in " +
                "another attempt or another run. Build them in the params lambda of the execute call that runs this " +
                "unit of work. In a spec, run it with `{ ctx -> MyUow(ctx, ...) }.firstAttempt(principal) { params }`"
            coVerify(exactly = 1) { employees.update(any(), any<Employee>()) }
        }

        test("one proof in two units of one attempt is refused with the within-attempt text") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val shared = proof(x)
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, null)
                    .then(moves("First")) { StepParams(proven(shared) { x }) }
                    .then(moves("Second")) { StepParams(proven(shared) { y }) }
                    .execute()
            }.message shouldBe "This proof for test.write already runs a unit of work in this attempt. One proof " +
                "runs one unit of work: get a proof for each"
            noWrites()
        }

        test("a proof another run used is refused with today's text, word for word") {
            val x = employee(department = home.id())
            val used = proof(x)
            uowx.compose(TestPrincipal, null).then(moves("First")) { StepParams(proven(used) { x }) }.execute()
            clearMocks(employees)
            events.clear()
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, null).then(moves("First")) { StepParams(proven(used) { x }) }.execute()
            }.message shouldBe "This proof for test.write was already used to run a unit of work. One proof runs " +
                "one unit of work: get a new proof for another run"
            events shouldBe listOf()
        }

        test("a proof issued for another principal is refused before any repository call") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, null)
                    .then(moves("First")) { proving(x) }
                    .then(moves("Second")) { StepParams(proven(TestProof(OtherPrincipal, y) { }) { y }) }
                    .execute()
            }.message shouldBe "The proof for test.write on ${y.id().stringValue()} was issued for another " +
                "principal than the one this unit of work runs under. Run it under the proof's principal"
            noWrites()
        }
    }

    context("idempotency keys") {
        test("each unit's row carries its own key, and one key may serve units of other names") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val z = employee(department = home.id())
            val keyedMoves = { name: String ->
                keyed(name) { p -> update(checkNotNull(p.employee).model()) { changeDepartment(away) } }
            }
            uowx.compose(TestPrincipal, null)
                .then(keyedMoves("KeyedFirst")) { provingKeyed(x, "k") }
                .then(keyedMoves("KeyedSecond")) { provingKeyed(y, "k") }
                .then(moves("Unkeyed")) { proving(z) }
                .execute()
            events.map { it.uowName.toString() to it.idempotencyKey } shouldBe listOf(
                "KeyedFirst" to idempotencyKey("k"), "KeyedSecond" to idempotencyKey("k"), "Unkeyed" to null,
            )
        }
    }

    context("what a chain refuses before a unit's block runs") {
        test("a unit that holds another Guarding than the first unit's") {
            val x = employee(department = home.id())
            var performed = false
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, null)
                    .then(moves("First")) { proving(x) }
                    .then(unit("Other", guarding = Guarding(Employee::class)) { performed = true; "other" }) {
                        StepParams(null)
                    }
                    .execute()
            }.message shouldBe "Other holds another Guarding than the first unit of its chain. The units of a chain " +
                "share one Guarding, the application's"
            performed shouldBe false
            noWrites()
        }

        test("a unit configured with FULL_UOW, or without roundtripped results") {
            val x = employee(department = home.id())
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, null)
                    .then(moves("Full", Configuration(writeTxScope = WriteTxScope.FULL_UOW))) { proving(x) }
                    .execute()
            }.message shouldBe "Full is configured with WriteTxScope.FULL_UOW, and a chain writes in one " +
                "transaction opened for the flush: run it with execute, or configure it with WriteTxScope.FLUSH"
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, null)
                    .then(moves("Raw", Configuration(returnRoundtrippedModels = false))) { proving(x) }
                    .execute()
            }.message shouldBe "Raw is configured with returnRoundtrippedModels = false, and a chain returns every " +
                "result roundtripped: run it with execute, or drop that setting"
            noWrites()
        }

        test("two units of one attempt with one name and key: the second, before its block") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            var performed = 0
            val keyedMoves = keyed("Keyed") { p ->
                performed += 1
                update(checkNotNull(p.employee).model()) { changeDepartment(away) }
            }
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, null)
                    .then(keyedMoves) { provingKeyed(x, "k") }
                    .then(keyedMoves) { provingKeyed(y, "k") }
                    .execute()
            }.message shouldBe "Keyed carries the idempotency key k, and an earlier unit of its chain with the same " +
                "name carries it too. A chain writes one row per unit, deduped on name and key: give each unit its " +
                "own key"
            performed shouldBe 1
            noWrites()
        }
    }

    context("locks") {
        test("a later unit that reads a guarded model an earlier unit changed is refused before any repository call") {
            val x = employee(department = home.id())
            shouldThrow<ChainOverlapException> {
                uowx.compose(TestPrincipal, null)
                    .then(moves("First")) { proving(x) }
                    .then(moves("Second")) { proving(x) }
                    .execute()
            }.message shouldBe refusedBy("Second", x)
            noWrites()
        }

        test("an earlier unit's aggregate owning a guarded model it changed commits beside a later unit's write") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val owner = DeptAggregate(
                randomDepartmentId(), "Owner", randomEmployeeId(), 1, BUBALEH, listOf<Employee>(),
                persistentState(V1, null),
            )
            uowx.compose(TestPrincipal, null)
                .then(unit("Owns") { p ->
                    val moved = update(checkNotNull(p.employee).model()) { changeDepartment(away) }
                    update(
                        DeptAggregate(
                            owner.id(), "Owner", owner.boss, 1, BUBALEH, listOf(moved), persistentState(V1, null),
                        )
                            .rename("Renamed"),
                    )
                    moved
                }) { proving(x) }
                .then(moves("Second")) { proving(y) }
                .execute()
            transactions shouldBe 1
            coVerify(exactly = 2) { employees.update(any(), any<Employee>()) }
            coVerify(exactly = 1) { aggregates.update(any(), any<DeptAggregate<*>>()) }
        }

        test("a model an earlier unit kept, updated by a later unit, comes back written in the first unit's result") {
            val x = employee(department = home.id())
            val written = employee(id = x.id(), department = away.id())
            coEvery { employees.update(any(), any<Employee>()) } returns written
            val (kept, moved) = uowx.compose(TestPrincipal, null)
                .then(unit("Keeps") { p -> notChanged(checkNotNull(p.employee).model()) }) { proving(x) }
                .then(moves("Moves")) { proving(x) }
                .execute()
            coVerify(exactly = 1) { employees.update(any(), any<Employee>()) }
            kept shouldBeSameInstanceAs written
            moved shouldBeSameInstanceAs written
        }
    }

    context("results") {
        val orphan = OrphanedDepartment(randomDepartmentId(), "Orphan", 1, BUBALEH, persistentState(V1, null))
        val boss = employee(department = orphan.id())
        fun adopts(name: String) = unit(name) { update(orphan) { addBoss(boss) } }

        test("a bare result whose model a later unit moved to another class is refused before any repository call") {
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, null)
                    .then(unit("Keeps") { notChanged(orphan) }) { StepParams(null) }
                    .then(adopts("Adopts")) { StepParams(null) }
                    .execute()
            }.message shouldBe "Keeps returns model [${orphan.id().stringValue()}] as a OrphanedDepartment, and a " +
                "later unit of its chain left it a OwnedDepartment, which the result would not hold. Build the " +
                "result with roundtrip { }, asking for a type both share"
            noWrites()
        }

        test("the same for a list, the known limit: the declared type would admit the state the chain wrote") {
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, null)
                    .then(unit("Keeps") { listOf<Department<*>>(notChanged(orphan)) }) { StepParams(null) }
                    .then(adopts("Adopts")) { StepParams(null) }
                    .execute()
            }.message shouldBe "Keeps returns model [${orphan.id().stringValue()}] as a OrphanedDepartment, and a " +
                "later unit of its chain left it a OwnedDepartment, which the result would not hold. Build the " +
                "result with roundtrip { }, asking for a type both share"
            noWrites()
        }

        test("a pair of models without roundtrip { } is refused; with it, the pair comes back written") {
            val x = employee(department = home.id())
            val written = employee(id = x.id(), department = away.id())
            coEvery { employees.update(any(), any<Employee>()) } returns written
            shouldThrow<IllegalStateException> {
                uowx.compose(TestPrincipal, null)
                    .then(unit("Pairs") { p ->
                        update(checkNotNull(p.employee).model()) { changeDepartment(away) } to "moved"
                    }) { proving(x) }
                    .execute()
            }.message shouldBe "Pairs returns models in a container the default roundtrip does not rebuild, so they " +
                "would come back as they were before the write. In a chain, build such a result with roundtrip { }"
            noWrites()
            val result = uowx.compose(TestPrincipal, null)
                .then(unit("Pairs") { p ->
                    val moved = update(checkNotNull(p.employee).model()) { changeDepartment(away) }
                    roundtrip { lookup -> lookup(moved) to "moved" }
                }) { proving(x) }
                .execute()
            result shouldBe (written to "moved")
            (result as Pair<*, *>).first shouldBeSameInstanceAs written
        }
    }

    context("versions across units") {
        test("a touch at one version and an update at the next retry, and the retry writes once at one version") {
            val x = employee(department = home.id())
            val moved = at(2, x)
            val updated = mutableListOf<Employee>()
            coEvery { employees.update(any(), any<Employee>()) } answers {
                secondArg<Employee>().also { updated += it }
            }
            uowx.compose(TestPrincipal, retrying)
                .then(unit("Touches") { p -> touch(checkNotNull(p.employee).model()) }) { proving(x, moved) }
                .then(moves("Moves")) { proving(moved) }
                .execute()
            updated.map { it.version() } shouldBe listOf(version(2))
            coVerify(exactly = 0) { employees.touch(any(), any<Employee>()) }
            events.map { row -> row.modelEvents.map { it.second } } shouldBe listOf(
                listOf(),
                listOf(DepartmentChanged(x.id(), home.id(), away.id())),
            )
        }

        test("a later unit that touches, through its own proof, an older version than an earlier unit touched") {
            val x = employee(department = home.id())
            val newer = at(2, x)
            val touches = { name: String -> unit(name) { p -> touch(checkNotNull(p.employee).model()) } }
            shouldThrow<StaleRecordException> {
                uowx.compose(TestPrincipal, null)
                    .then(touches("TouchesNewer")) { proving(newer) }
                    .then(touches("TouchesOlder")) { proving(x) }
                    .execute()
            }.modelIds shouldBe setOf(x.id())
            noWrites()
            shouldThrow<StaleRecordException> {
                uowx.compose(TestPrincipal, null)
                    .then(touches("TouchesOlder")) { proving(x) }
                    .then(touches("TouchesNewer")) { proving(newer) }
                    .execute()
            }.modelIds shouldBe setOf(x.id())
            noWrites()
        }

        test("a later unit that touches, keeps or declines an older version than an earlier unit updated") {
            val read: Department<*> = department("D")
            val newer: Department<*> = OrphanedDepartment(
                read.id(), read.name, read.headcount, read.ration, persistentState(version(2), null),
            )
            val laterUnits = listOf<suspend GuardedChangesDsl<TestProof<*>>.(StepParams) -> Any>(
                { touch(read) },
                { notChanged(read) },
                { update(read) { this } },
            )
            for (later in laterUnits) {
                shouldThrow<StaleRecordException> {
                    uowx.compose(TestPrincipal, null)
                        .then(unit("Renames") { update(newer) { rename("Renamed") } }) { StepParams(null) }
                        .then(unit("Later", body = later)) { StepParams(null) }
                        .execute()
                }.modelIds shouldBe setOf(read.id())
            }
            shouldThrow<StaleRecordException> {
                uowx.compose(TestPrincipal, null)
                    .then(unit("Keeps") { notChanged(newer) }) { StepParams(null) }
                    .then(unit("Touches") { touch(read) }) { StepParams(null) }
                    .execute()
            }.modelIds shouldBe setOf(read.id())
            noWrites()
            uowx.compose(TestPrincipal, null)
                .then(unit("Renames") { update(newer) { rename("Renamed") } }) { StepParams(null) }
                .then(unit("Touches") { touch(newer) }) { StepParams(null) }
                .execute()
            coVerify(exactly = 1) { departments.update(any(), any<Department<*>>()) }
            coVerify(exactly = 0) { departments.touch(any(), any<Department<*>>()) }
        }

        test("a later unit that reads what an earlier unit kept needs no registration of its own, at that version") {
            val x = employee(department = home.id())
            val readsOnly = unit("ReadsOnly") { p -> checkNotNull(p.employee).model(); "decided" }
            shouldThrow<IllegalStateException> {
                uowx.execute(TestPrincipal, readsOnly) { proving(x) }
            }.message shouldBe "ReadsOnly read [${x.id().stringValue()}] with model() and registered no change for " +
                "them. Call update(model) on each, or notChanged(model) to keep it as it is"
            uowx.compose(TestPrincipal, null)
                .then(unit("Keeps") { p -> notChanged(checkNotNull(p.employee).model()) }) { proving(x) }
                .then(readsOnly) { proving(x) }
                .execute()
            events.map { it.uowName.toString() } shouldBe listOf("Keeps", "ReadsOnly")
            events.clear()
            shouldThrow<StaleRecordException> {
                uowx.compose(TestPrincipal, null)
                    .then(unit("Touches") { p -> touch(checkNotNull(p.employee).model()) }) { proving(at(2, x)) }
                    .then(readsOnly) { proving(x) }
                    .execute()
            }.modelIds shouldBe setOf(x.id())
            noWrites()
        }

        test("a unit that keeps an aggregate owning a model and moves a newer read of it commits as execute does") {
            val x = employee(department = home.id())
            val newer = at(2, x)
            val owner = DeptAggregate(
                home.id(), "Home", randomEmployeeId(), 1, BUBALEH, listOf(x), persistentState(V1, null),
            )
            val updated = mutableListOf<Employee>()
            coEvery { employees.update(any(), any<Employee>()) } answers {
                secondArg<Employee>().also { updated += it }
            }
            val keepsAndMoves = unit("KeepsAndMoves") { p ->
                notChanged(owner)
                update(checkNotNull(p.employee).model()) { changeDepartment(away) }
            }
            uowx.execute(TestPrincipal, keepsAndMoves) { proving(newer) }
            uowx.compose(TestPrincipal, null).then(keepsAndMoves) { proving(newer) }.execute()
            updated.map { it.version() } shouldBe listOf(version(2), version(2))
            shouldThrow<StaleRecordException> {
                uowx.compose(TestPrincipal, null)
                    .then(unit("Keeps") { notChanged(owner) }) { StepParams(null) }
                    .then(moves("Moves")) { proving(newer) }
                    .execute()
            }.modelIds shouldBe setOf(x.id())
        }

        test("a version conflict that also moved a kept result's class retries, and the retry commits") {
            val read = department("D")
            val boss = randomEmployeeId()
            val owned = {
                OwnedDepartment(read.id(), read.name, boss, 1, read.ration, persistentState(version(2), null))
            }
            var attempts = 0
            uowx.compose(TestPrincipal, retrying)
                .then(unit("Keeps") {
                    attempts += 1
                    if (attempts == 1) notChanged(read) else notChanged(owned())
                }) { StepParams(null) }
                .then(unit("Renames") { update(owned()) { rename("Renamed") } }) { StepParams(null) }
                .execute()
            attempts shouldBe 2
            coVerify(exactly = 1) { departments.update(any(), any<Department<*>>()) }
        }

        for (order in listOf(PersistOrder.Registration, PersistOrder.Unspecified)) {
            test("an unguarded model touched, updated at another version and extended again still fails, in $order") {
                val dept: Department<*> = department("Touched")
                val reread: Department<*> = OrphanedDepartment(
                    dept.id(), dept.name, dept.headcount, dept.ration, persistentState(version(2), null),
                )
                val configuration = Configuration(persistOrder = order)
                val failed = shouldThrow<StaleRecordException> {
                    uowx.compose(TestPrincipal, null)
                        .then(unit("First", configuration) { touch(dept) }) { StepParams(null) }
                        .then(unit("Second", configuration) { update(reread) { rename("Second") } }) {
                            StepParams(null)
                        }
                        .then(unit("Third", configuration) {
                            val held = roundtrip { p -> p(reread) }
                            update(held) { rename("Third") }
                        }) { StepParams(null) }
                        .execute()
                }
                failed.modelIds shouldBe setOf(dept.id())
                failed.tableName shouldBe "OrphanedDepartment"
                noWrites()
            }
        }
    }

    context("persist order") {
        fun ordered(order: PersistOrder) = Configuration(persistOrder = order)

        test("Unspecified with Registration writes in registration order, one row after the other") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            uowx.compose(TestPrincipal, null)
                .then(moves("First", ordered(PersistOrder.Unspecified))) { proving(x) }
                .then(moves("Second", ordered(PersistOrder.Registration))) { proving(y) }
                .execute()
            coVerify(exactly = 2) { employees.update(any(), any<Employee>()) }
            coVerify(exactly = 0) { employees.update(any(), any<List<Employee>>()) }
        }

        test("Unspecified throughout writes unordered, in batches") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            uowx.compose(TestPrincipal, null)
                .then(moves("First", ordered(PersistOrder.Unspecified))) { proving(x) }
                .then(moves("Second", ordered(PersistOrder.Unspecified))) { proving(y) }
                .execute()
            coVerify(exactly = 0) { employees.update(any(), any<Employee>()) }
            coVerify(exactly = 1) { employees.update(any(), any<List<Employee>>()) }
        }

        test("one custom order is kept; two different ones, or one beside Unspecified, are refused before the write") {
            val x = employee(department = home.id())
            val y = employee(department = home.id())
            val byId = PersistOrder.Custom { a, b -> a.id().stringValue().compareTo(b.id().stringValue()) }
            val reversed = PersistOrder.Custom { a, b -> b.id().stringValue().compareTo(a.id().stringValue()) }
            val written = mutableListOf<EmployeeId>()
            coEvery { employees.update(any(), any<Employee>()) } answers {
                secondArg<Employee>().also { written += it.id() }
            }
            uowx.compose(TestPrincipal, null)
                .then(moves("First", ordered(byId))) { proving(x) }
                .then(moves("Second", ordered(PersistOrder.Registration))) { proving(y) }
                .execute()
            written shouldBe listOf(x.id(), y.id()).sortedBy { it.stringValue() }
            clearMocks(employees)
            events.clear()
            for (other in listOf(reversed, PersistOrder.Unspecified)) {
                shouldThrow<IllegalStateException> {
                    uowx.compose(TestPrincipal, null)
                        .then(moves("First", ordered(byId))) { proving(employee(department = home.id())) }
                        .then(moves("Second", ordered(other))) { proving(employee(department = home.id())) }
                        .execute()
                }.message shouldBe "First writes in one order, and its units carry [$byId, $other]. Give its units " +
                    "one PersistOrder.Custom, a named object or a data class, or none"
                noWrites()
            }
        }
    }
})
