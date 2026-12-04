package com.razz.eva.uow.func

import com.razz.eva.IdempotencyKey
import com.razz.eva.domain.Department
import com.razz.eva.domain.Department.OwnedDepartment
import com.razz.eva.domain.DepartmentEvent.OwnedDepartmentCreated
import com.razz.eva.domain.DepartmentId
import com.razz.eva.domain.EmployeeId
import com.razz.eva.domain.ModelState.NewState.Companion.newState
import com.razz.eva.domain.Ration.BUBALEH
import com.razz.eva.persistence.PersistenceException
import com.razz.eva.repository.DepartmentRepository
import com.razz.eva.uow.ExecutionContext
import com.razz.eva.uow.PersistOrder
import com.razz.eva.uow.TestPrincipal
import com.razz.eva.uow.guarded.EmployeesGuarded
import com.razz.eva.uow.guarded.FailedAttempt
import com.razz.eva.uow.guarded.GuardedUnitOfWork
import com.razz.eva.uow.guarded.TestProof
import com.razz.eva.uow.params.kotlinx.UowParams
import kotlinx.serialization.Serializable
import java.util.UUID

/**
 * A unit of the functional chains, named [uowName]: it adds a department named in its params, with the id they give or
 * a random one, or renames the stored department they name. Its onFailure records the failure and answers.
 */
internal class ChainedDepartmentUow(
    executionContext: ExecutionContext,
    private val uowName: String,
    order: PersistOrder,
    private val departments: DepartmentRepository,
    private val failures: MutableList<PersistenceException>,
) : GuardedUnitOfWork<TestPrincipal, TestProof<*>, ChainedDepartmentUow.Params, String>(
    executionContext,
    Configuration(retry = null, persistOrder = order),
    EmployeesGuarded,
    setOf(Department::class),
) {

    @Serializable
    data class Params(
        val name: String,
        val departmentId: String?,
        val renames: String?,
        override val idempotencyKey: IdempotencyKey?,
    ) : UowParams<Params> {
        override fun serialization() = serializer()
    }

    override fun name() = uowName

    override suspend fun tryPerform(principal: TestPrincipal, params: Params) = changes {
        val renamed = params.renames?.let { departments.find(DepartmentId(UUID.fromString(it))) }
        if (renamed != null) {
            update(renamed.rename(params.name)).id().stringValue()
        } else {
            val id = DepartmentId(params.departmentId?.let(UUID::fromString) ?: UUID.randomUUID())
            val boss = EmployeeId(UUID.randomUUID())
            val created = OwnedDepartmentCreated(id, params.name, boss, 1, BUBALEH)
            add(OwnedDepartment(id, params.name, boss, 1, BUBALEH, newState(created))).id().stringValue()
        }
    }

    override suspend fun onFailure(attempt: FailedAttempt, params: Params, ex: PersistenceException): String {
        failures += ex
        return "answered ${params.name}"
    }
}
