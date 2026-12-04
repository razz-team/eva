package com.razz.eva.uow.guarded

import com.razz.eva.domain.Department
import com.razz.eva.events.EventPublisher
import com.razz.eva.events.UowEvent
import com.razz.eva.persistence.PersistenceException.StaleRecordException
import com.razz.eva.persistence.WithCtxConnectionTransactionManager
import com.razz.eva.repository.EntityRepos
import com.razz.eva.repository.EventRepository
import com.razz.eva.repository.ModelRepos
import com.razz.eva.uow.BaseUnitOfWork.Configuration
import com.razz.eva.uow.ExecutionContext
import com.razz.eva.uow.Persisting
import com.razz.eva.uow.Retry.StaleRecordFixedRetry
import com.razz.eva.uow.TestPrincipal
import com.razz.eva.uow.UnitOfWorkExecutor
import com.razz.eva.uow.guarded.Fixtures.department
import com.razz.eva.uow.params.kotlinx.KotlinxParamsSerializer
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.opentelemetry.api.OpenTelemetry
import java.time.Duration.ofMillis
import java.time.Instant
import java.time.InstantSource

/** The clock a chain's units read: one instant for every unit of an attempt, and a new one for each attempt. */
class ChainClockSpec : FunSpec({

    val home = department("Home")
    var ticks = 0L
    // every read moves on, so two reads of it never agree
    val ticking = InstantSource { Instant.ofEpochSecond(1_000_000L + ticks++) }
    var rows = 0
    var refusing: (Int) -> Unit = {}
    val uowx = UnitOfWorkExecutor(
        listOf(),
        Persisting(
            transactionManager = WithCtxConnectionTransactionManager(),
            modelRepos = ModelRepos(),
            entityRepos = EntityRepos(),
            eventRepository = object : EventRepository {
                override suspend fun add(uowEvent: UowEvent) = refusing(rows++)
            },
            eventPublisher = object : EventPublisher {
                override suspend fun publish(uowEvent: UowEvent) = Unit
            },
            paramsSerializer = KotlinxParamsSerializer(),
        ),
        ticking,
        OpenTelemetry.noop(),
    )
    fun reads(name: String, seen: MutableList<Pair<String, Instant>>) = { ctx: ExecutionContext ->
        object : GuardedUnitOfWork<TestPrincipal, TestProof<*>, StepParams, Any>(
            ctx, Configuration.default(), EmployeesGuarded, setOf(Department::class),
        ) {
            override fun name() = name
            override suspend fun tryPerform(principal: TestPrincipal, params: StepParams) = changes {
                seen += name to clock.instant()
                notChanged(home)
            }
        }
    }

    test("every unit of one attempt reads one instant, then and thenEach alike; a retry reads a new one") {
        val seen = mutableListOf<Pair<String, Instant>>()
        refusing = { row -> if (row == 0) throw StaleRecordException(setOf(home.id()), "departments") }
        uowx.compose(TestPrincipal, StaleRecordFixedRetry(1, ofMillis(0)))
            .then(reads("A", seen)) { StepParams(null) }
            .then(reads("B", seen)) { StepParams(null) }
            .thenEach({ listOf(1, 2) }, reads("Each", seen)) { StepParams(null) }
            .execute()
        seen.map { it.first } shouldBe listOf("A", "B", "Each", "Each", "A", "B", "Each", "Each")
        val (first, retry) = seen.map { it.second }.chunked(4)
        first.toSet().size shouldBe 1
        retry.toSet().size shouldBe 1
        retry.first() shouldNotBe first.first()
    }
})
