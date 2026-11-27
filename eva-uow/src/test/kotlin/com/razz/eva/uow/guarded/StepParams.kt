package com.razz.eva.uow.guarded

import com.razz.eva.domain.Employee
import com.razz.eva.uow.params.kotlinx.UowParams
import kotlinx.serialization.Serializable

/** The params of a chain step in these specs: an employee under its proof, or none. */
@Serializable
internal data class StepParams(
    val employee: Proven<TestProof<Employee>, Employee>?,
) : UowParams<StepParams> {
    override fun serialization() = serializer()
}
