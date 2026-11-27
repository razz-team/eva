package com.razz.eva.uow.func

import com.razz.eva.domain.Department
import com.razz.eva.domain.Department.Companion.newDepartment
import com.razz.eva.domain.DepartmentId
import com.razz.eva.domain.EmployeeId
import com.razz.eva.domain.Ration.SHAKSHOUKA
import com.razz.eva.domain.Version.Companion.version
import com.razz.eva.persistence.PersistenceException.StaleRecordException
import com.razz.eva.test.schema.Tables.DEPARTMENTS
import com.razz.eva.test.schema.tables.records.DepartmentsRecord
import com.razz.eva.uow.BaseUnitOfWork.Configuration
import com.razz.eva.uow.Clocks.fixedUTC
import com.razz.eva.uow.ExecutionContext
import com.razz.eva.uow.TestPrincipal
import com.razz.eva.uow.UnitOfWorkExecutor
import com.razz.eva.uow.guarded.ChildParams
import com.razz.eva.uow.guarded.EmployeesGuarded
import com.razz.eva.uow.guarded.GuardedUnitOfWork
import com.razz.eva.uow.guarded.TestProof
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.IsolationMode.InstancePerLeaf
import io.kotest.matchers.shouldBe
import java.time.Duration.ofDays
import java.util.UUID.randomUUID
import kotlin.random.Random.Default.nextInt

class TouchPersistenceSpec : PersistenceBaseSpec({

    isolationMode = InstancePerLeaf

    val writableRepository = module.writableRepository
    // a day after the department was stored, so a touch that stamped the row would show
    val uowx = UnitOfWorkExecutor(listOf(), module.persisting, fixedUTC(module.now + ofDays(1)), module.openTelemetry)
    fun touching(department: Department<*>) = { ctx: ExecutionContext ->
        object : GuardedUnitOfWork<TestPrincipal, TestProof<*>, ChildParams, Department<*>>(
            ctx, Configuration(retry = null), EmployeesGuarded, setOf(Department::class),
        ) {
            override suspend fun tryPerform(principal: TestPrincipal, params: ChildParams) =
                changes { touch(department) }
        }
    }
    suspend fun stored(id: DepartmentId): DepartmentsRecord {
        val query = module.dslContext.selectFrom(DEPARTMENTS).where(DEPARTMENTS.ID.eq(id.id))
        return module.queryExecutor.executeSelect(module.dslContext, query, DEPARTMENTS).single()
    }

    Given("A stored department") {
        val department = writableRepository.add(
            newDepartment("touched_dep${nextInt(100000)}", EmployeeId(randomUUID()), 1, SHAKSHOUKA),
        )
        val before = stored(department.id())

        When("A unit of work touches it") {
            val touched = uowx.execute(TestPrincipal, touching(department)) { ChildParams }

            Then("Its version moves on by one, and no other column changes") {
                val after = stored(department.id())
                val storedVersion = checkNotNull(before.getVersion())
                after.getVersion() shouldBe storedVersion + 1
                after.getRecordUpdatedAt() shouldBe before.getRecordUpdatedAt()
                after.copy().apply { setVersion(storedVersion) } shouldBe before.copy()
                touched.version() shouldBe version(storedVersion + 1)
            }
        }

        When("Another write moves it on before the touch") {
            writableRepository.update(department.rename("moved on"))
            val attempt = suspend { uowx.execute(TestPrincipal, touching(department)) { ChildParams } }

            Then("The touch fails stale and leaves the row as the other write left it") {
                val moved = stored(department.id())
                shouldThrow<StaleRecordException> { attempt() }.modelIds shouldBe setOf(department.id())
                stored(department.id()) shouldBe moved
            }
        }
    }
})
