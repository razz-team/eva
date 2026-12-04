package com.razz.eva.uow.guarded

import com.razz.eva.IdempotencyKey
import com.razz.eva.domain.Employee
import com.razz.eva.uow.params.kotlinx.UowParams
import kotlinx.serialization.Serializable

/** The params of a keyed chain step in these specs: an employee under its proof, or none, and the step's key. */
@Serializable
internal data class KeyedStepParams(
    val employee: Proven<TestProof<Employee>, Employee>?,
    override val idempotencyKey: IdempotencyKey,
) : UowParams<KeyedStepParams> {
    override fun serialization() = serializer()
}
