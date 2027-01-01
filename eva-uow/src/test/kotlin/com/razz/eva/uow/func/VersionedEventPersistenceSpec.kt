package com.razz.eva.uow.func

import com.razz.eva.IdempotencyKey
import com.razz.eva.events.EventFormat
import com.razz.eva.repository.EntityRepos
import com.razz.eva.repository.ModelRepos
import com.razz.eva.repository.ModelRepository
import com.razz.eva.repository.hasRepo
import com.razz.eva.serialization.json.JsonFormat
import com.razz.eva.uow.IssueAndSpendVoucherUow
import com.razz.eva.uow.Persisting
import com.razz.eva.uow.TestPrincipal
import com.razz.eva.uow.UnitOfWorkExecutor
import com.razz.eva.uow.Voucher
import com.razz.eva.uow.VoucherEvent
import com.razz.eva.uow.VoucherId
import com.razz.eva.uow.params.kotlinx.KotlinxParamsSerializer
import com.razz.eva.uow.withFactory
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import io.opentelemetry.api.OpenTelemetry
import java.time.Instant
import java.util.UUID.randomUUID

class VersionedEventPersistenceSpec : PersistenceBaseSpec({

    Given("A model that raises a versioned event and one that is not") {
        val vouchers = mockk<ModelRepository<VoucherId, Voucher>> {
            coEvery { add(any(), any<Voucher>()) } answers { secondArg() }
        }
        val format = EventFormat(JsonFormat.json.serializersModule)
        val uowx = UnitOfWorkExecutor(
            factories = listOf(IssueAndSpendVoucherUow::class withFactory { IssueAndSpendVoucherUow(it) }),
            persisting = Persisting(
                transactionManager = module.transactionManager,
                modelRepos = ModelRepos(Voucher::class hasRepo vouchers),
                entityRepos = EntityRepos(),
                eventRepository = module.eventRepository,
                paramsSerializer = KotlinxParamsSerializer(),
                eventFormat = format,
            ),
            clock = module.clock,
            openTelemetry = OpenTelemetry.noop(),
        )
        val id = VoucherId(randomUUID())
        val expires = Instant.parse("2027-01-31T10:15:30.123Z")
        val key = IdempotencyKey.random()

        When("Principal performs the unit of work") {
            module.eventRepository.warmup()
            uowx.execute(IssueAndSpendVoucherUow::class, TestPrincipal) {
                IssueAndSpendVoucherUow.Params(id, 5, expires, key)
            }
            val (issued, spent) = module.eventQueries.getUowEvent(key).modelEvents.map { (event, _) -> event }

            Then("The versioned event is read back from its row as its class") {
                issued.version.toString() shouldBe "2 268254e7 2fe14d45"
                issued.read<VoucherEvent.Issued>(format) shouldBe VoucherEvent.Issued(id, 5, expires)
            }

            And("The other one has no version and the JSON it wrote") {
                spent.version shouldBe null
                spent.payload.toString() shouldBe """{"spent":true}"""
            }
        }
    }
})
