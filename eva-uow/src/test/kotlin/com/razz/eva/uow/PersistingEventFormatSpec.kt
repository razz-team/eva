package com.razz.eva.uow

import com.razz.eva.domain.Employee
import com.razz.eva.events.EventFormat
import com.razz.eva.events.UowEvent
import com.razz.eva.persistence.WithCtxConnectionTransactionManager
import com.razz.eva.repository.EmployeeRepository
import com.razz.eva.repository.EntityRepos
import com.razz.eva.repository.ModelRepos
import com.razz.eva.repository.ModelRepository
import com.razz.eva.repository.hasRepo
import com.razz.eva.IdempotencyKey
import com.razz.eva.serialization.json.JsonFormat
import com.razz.eva.uow.params.kotlinx.KotlinxParamsSerializer
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.mockk
import io.opentelemetry.api.OpenTelemetry
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.contextual
import kotlinx.serialization.modules.overwriteWith
import java.time.Instant
import java.util.UUID

/** Writes instants as text that starts with a mark, under the name of eva's own serializer: the shape is the same. */
private object MarkedInstant : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("Instant", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeString("at $value")
    override fun deserialize(decoder: Decoder): Instant = Instant.parse(decoder.decodeString().removePrefix("at "))
}

class PersistingEventFormatSpec : ShouldSpec({

    val written = mutableListOf<UowEvent>()

    fun persisting(modelRepos: ModelRepos, eventFormat: EventFormat) = Persisting(
        transactionManager = WithCtxConnectionTransactionManager(),
        modelRepos = modelRepos,
        entityRepos = EntityRepos(),
        eventRepository = DummyEventRepository { written += it },
        paramsSerializer = KotlinxParamsSerializer(),
        eventFormat = eventFormat,
    )

    should("not be built over a model whose versioned event cannot be published") {
        val failure = shouldThrow<IllegalStateException> {
            persisting(ModelRepos(Coupon::class hasRepo mockk()), EventFormat(JsonFormat.json.serializersModule))
        }
        failure.message shouldContain "Coupon.Printed: it has no pin yet, add Pin("
    }

    fun withoutFormat(modelRepos: ModelRepos) = Persisting(
        transactionManager = WithCtxConnectionTransactionManager(),
        modelRepos = modelRepos,
        eventRepository = DummyEventRepository(),
        paramsSerializer = KotlinxParamsSerializer(),
    )

    should("not be built without a format over a model with a versioned event") {
        shouldThrow<IllegalStateException> {
            withoutFormat(ModelRepos(Voucher::class hasRepo mockk()))
        }.message shouldBe "Persisting needs the EventFormat of the service for Voucher.Issued"
    }

    should("need no format when no event is versioned") {
        shouldNotThrowAny { withoutFormat(ModelRepos(Employee::class hasRepo EmployeeRepository(mockk(), mockk()))) }
    }

    should("check the events with the serializers of its format") {
        val withoutInstants = EventFormat(SerializersModule { })
        shouldThrow<IllegalStateException> {
            persisting(ModelRepos(Voucher::class hasRepo mockk()), withoutInstants)
        }.message shouldContain "Voucher.Issued: modelId has no serializer: EventFormat has none for UUID"
    }

    should("publish events in its format") {
        val vouchers = mockk<ModelRepository<VoucherId, Voucher>> {
            coEvery { add(any(), any<Voucher>()) } answers { secondArg() }
        }
        val marking = EventFormat(
            JsonFormat.json.serializersModule.overwriteWith(SerializersModule { contextual(MarkedInstant) }),
        )
        val uowx = UnitOfWorkExecutor(
            factories = listOf(IssueAndSpendVoucherUow::class withFactory { IssueAndSpendVoucherUow(it) }),
            persisting = persisting(ModelRepos(Voucher::class hasRepo vouchers), marking),
            clock = Clocks.fixedUTC(Instant.EPOCH),
            openTelemetry = OpenTelemetry.noop(),
        )
        val id = VoucherId(UUID.randomUUID())
        uowx.execute(IssueAndSpendVoucherUow::class, TestPrincipal) {
            IssueAndSpendVoucherUow.Params(id, 5, Instant.EPOCH, IdempotencyKey.random())
        }
        val issued = written.single().integrationEvents.first()
        issued.payload["expires"].toString() shouldBe "\"at 1970-01-01T00:00:00Z\""
        issued.read<VoucherEvent.Issued>(marking) shouldBe VoucherEvent.Issued(id, 5, Instant.EPOCH)
    }
})
