package com.razz.eva.uow.guarded

import com.razz.eva.IdempotencyKey
import com.razz.eva.uow.params.kotlinx.UowParams
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/** Params that carry an idempotency key, which a chain refuses. */
@Serializable
internal data class KeyedStepParams(
    @Transient override val idempotencyKey: IdempotencyKey? = IdempotencyKey.random(),
) : UowParams<KeyedStepParams> {
    override fun serialization() = serializer()
}
