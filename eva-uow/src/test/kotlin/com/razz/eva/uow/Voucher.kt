package com.razz.eva.uow

import com.razz.eva.IdempotencyKey
import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelCreatedEvent
import com.razz.eva.domain.ModelEvent
import com.razz.eva.domain.ModelId
import com.razz.eva.domain.ModelState
import com.razz.eva.domain.ModelState.NewState.Companion.newState
import com.razz.eva.domain.Pin
import com.razz.eva.domain.VersionedEvent
import com.razz.eva.domain.Wire
import com.razz.eva.uow.composable.UnitOfWork
import com.razz.eva.uow.params.kotlinx.UowParams
import kotlinx.serialization.Contextual
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

@JvmInline
@Serializable
value class VoucherId(override val id: @Contextual UUID) : ModelId<UUID>

sealed class VoucherEvent : ModelEvent<VoucherId> {

    override val modelName = "Voucher"

    @Wire("Voucher", Pin("268254e7"), Pin("2fe14d45"))
    data class Issued(
        override val modelId: VoucherId,
        val amount: Long,
        val expires: @Contextual Instant? = null,
    ) : VoucherEvent(), VersionedEvent<VoucherId>, ModelCreatedEvent<VoucherId>

    data class Spent(override val modelId: VoucherId, val code: String) : VoucherEvent() {
        override fun integrationEvent() = buildJsonObject { put("spent", true) }
    }
}

class Voucher(
    id: VoucherId,
    modelState: ModelState<VoucherId, VoucherEvent>,
) : Model<VoucherId, VoucherEvent>(id, modelState) {

    fun spend(code: String) = Voucher(id(), raiseEvent(VoucherEvent.Spent(id(), code)))

    companion object {
        fun issue(id: VoucherId, amount: Long, expires: Instant?) =
            Voucher(id, newState(VoucherEvent.Issued(id, amount, expires)))
    }
}

class IssueAndSpendVoucherUow(
    executionContext: ExecutionContext,
) : UnitOfWork<TestPrincipal, IssueAndSpendVoucherUow.Params, VoucherId>(executionContext) {

    @Serializable
    data class Params(
        val id: VoucherId,
        val amount: Long,
        val expires: @Contextual Instant,
        override val idempotencyKey: IdempotencyKey,
    ) : UowParams<Params> {
        override fun serialization() = serializer()
    }

    override suspend fun tryPerform(principal: TestPrincipal, params: Params) = changes {
        add(Voucher.issue(params.id, params.amount, params.expires).spend("1234")).id()
    }
}

/** The service with this event never pinned what its JSON looks like. */
sealed class CouponEvent : ModelEvent<VoucherId> {

    override val modelName = "Coupon"

    @Wire("Coupon")
    data class Printed(override val modelId: VoucherId) : CouponEvent(), VersionedEvent<VoucherId>
}

abstract class AnyCoupon<E : CouponEvent>(
    id: VoucherId,
    modelState: ModelState<VoucherId, E>,
) : Model<VoucherId, E>(id, modelState)

class Coupon(id: VoucherId, modelState: ModelState<VoucherId, CouponEvent>) : AnyCoupon<CouponEvent>(id, modelState)

class GenericCoupon<E : CouponEvent>(id: VoucherId, modelState: ModelState<VoucherId, E>) : AnyCoupon<E>(id, modelState)
