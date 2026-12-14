package com.razz.eva.uow.func

import com.razz.eva.domain.DepartmentId
import com.razz.eva.domain.DeptAggregate
import com.razz.eva.domain.DeptAggregate.Companion.newDeptAggregate
import com.razz.eva.domain.DeptBadge
import com.razz.eva.domain.Employee
import com.razz.eva.domain.Employee.Companion.newEmployee
import com.razz.eva.domain.EmployeeId
import com.razz.eva.domain.Model
import com.razz.eva.domain.Name
import com.razz.eva.domain.Ration.BUBALEH
import com.razz.eva.domain.Tag
import com.razz.eva.domain.Version.Companion.version
import com.razz.eva.domain.mutating
import com.razz.eva.persistence.executor.QueryExecutor
import com.razz.eva.repository.DeptAggregateRepository
import com.razz.eva.repository.DeptBadgeRepository
import com.razz.eva.repository.EntityRepos
import com.razz.eva.repository.JooqOwnedEntityRepository
import com.razz.eva.repository.ModelRepos
import com.razz.eva.repository.TagRepository
import com.razz.eva.repository.hasEntityRepo
import com.razz.eva.repository.hasRepo
import com.razz.eva.uow.BaseUnitOfWork.Configuration
import com.razz.eva.uow.ExecutionContext
import com.razz.eva.uow.Holding.Companion.newHolding
import com.razz.eva.uow.Persisting
import com.razz.eva.uow.PersistOrder
import com.razz.eva.uow.PersistOrder.Registration
import com.razz.eva.uow.PersistOrder.Unspecified
import com.razz.eva.uow.TestPrincipal
import com.razz.eva.uow.UnitOfWorkExecutor
import com.razz.eva.uow.composable.ChangesDsl
import com.razz.eva.uow.composable.DummyUow
import com.razz.eva.uow.composable.UnitOfWork
import com.razz.eva.uow.guarded.ChainOverlapException
import com.razz.eva.uow.guarded.ChildParams
import com.razz.eva.uow.guarded.EmployeesGuarded
import com.razz.eva.uow.guarded.GuardedChangesDsl
import com.razz.eva.uow.guarded.GuardedUnitOfWork
import com.razz.eva.uow.guarded.Guarding
import com.razz.eva.uow.guarded.Proven
import com.razz.eva.uow.guarded.Proven.Companion.proven
import com.razz.eva.uow.guarded.TestProof
import com.razz.eva.uow.params.kotlinx.KotlinxParamsSerializer
import com.razz.eva.uow.params.kotlinx.UowParams
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.IsolationMode.InstancePerLeaf
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.opentelemetry.api.OpenTelemetry
import kotlinx.serialization.Serializable
import com.razz.eva.test.schema.Tables.DEPT_BADGES
import com.razz.eva.test.schema.tables.records.DeptBadgesRecord
import org.jooq.Condition
import org.jooq.DMLQuery
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.StoreQuery
import org.jooq.Table
import java.util.Collections
import java.util.UUID.randomUUID
import kotlin.reflect.KClass

/** Departments that own badges, written through units of work on a database. */
class OwnedEntitiesPersistenceSpec : PersistenceBaseSpec({

    isolationMode = InstancePerLeaf

    val writes = BadgeWrites(module.queryExecutor)
    val badgeRepo = DeptBadgeRepository(writes, module.dslContext)
    val aggregateRepo = DeptAggregateRepository(module.queryExecutor, module.dslContext, module.employeeRepo, badgeRepo)
    @Suppress("UNCHECKED_CAST")
    val aggregateClass = DeptAggregate::class as KClass<DeptAggregate<List<Employee>>>
    fun executor(badges: JooqOwnedEntityRepository<DeptBadge, DeptBadge.Key, DeptBadgesRecord>) = UnitOfWorkExecutor(
        factories = listOf(),
        persisting = Persisting(
            transactionManager = module.transactionManager,
            modelRepos = ModelRepos(
                aggregateClass hasRepo
                    DeptAggregateRepository(module.queryExecutor, module.dslContext, module.employeeRepo, badges),
                Employee::class hasRepo module.employeeRepo,
            ),
            entityRepos = EntityRepos(
                DeptBadge::class hasEntityRepo badges,
                Tag::class hasEntityRepo TagRepository(module.queryExecutor, module.dslContext),
            ),
            eventRepository = module.eventRepository,
            paramsSerializer = KotlinxParamsSerializer(),
        ),
        clock = module.clock,
        openTelemetry = OpenTelemetry.noop(),
    )
    val uowx = executor(badgeRepo)
    fun <R : Any> unit(name: String, order: PersistOrder, block: suspend ChangesDsl.() -> R) =
        { ctx: ExecutionContext -> Block(ctx, name, order, block) }
    suspend fun <R : Any> perform(name: String, order: PersistOrder, block: suspend ChangesDsl.() -> R): R =
        uowx.execute(TestPrincipal, unit(name, order, block)) { DummyUow.Params }
    fun <R : Any> guarded(name: String, order: PersistOrder, block: suspend GuardedChangesDsl<TestProof<*>>.() -> R) =
        { ctx: ExecutionContext -> GuardedBlock(ctx, name, order, block) }
    fun newDept() = newDeptAggregate("owning-${randomUUID()}", EmployeeId(), BUBALEH)
    suspend fun seeded(vararg badges: Pair<String, Int>): DeptAggregate<List<Employee>> {
        val dept = newDept()
        perform("Seed", Registration) {
            val added: StoredDept = add {
                badges.fold(dept) { held, (name, level) -> held.award(DeptBadge(dept.id(), name, level)) }
            }
            added
        }
        writes.statements.clear()
        return checkNotNull(aggregateRepo.find(dept.id()))
    }
    suspend fun stored(dept: DeptAggregate<*>) = badgeRepo.listByDepartment(dept.id()).map { it.name to it.level }
    suspend fun reload(dept: DeptAggregate<*>) = checkNotNull(aggregateRepo.find(dept.id()))
    fun badge(dept: DeptAggregate<*>, name: String, level: Int) = DeptBadge(dept.id(), name, level)
    fun kinds() = writes.statements.map { it.substringBefore(' ') }
    fun unordered(name: String, dept: Model<*, *>) = "$name writes aggregate [${dept.id().stringValue()}], which " +
        "owns entities, in PersistOrder.Unspecified. A unit that adds or updates an aggregate that owns entities " +
        "needs PersistOrder.Registration or a PersistOrder.Custom."

    Given("A new department that holds badges") {
        val dept = newDept()

        When("A unit of work adds it in registration order") {
            val added = perform("Add", Registration) {
                val awarded: StoredDept = add { dept.award(badge(dept, "gold", 1)).award(badge(dept, "silver", 2)) }
                awarded
            }

            Then("The department is inserted first, then its badges, and the result holds them as stored") {
                stored(dept) shouldContainExactlyInAnyOrder listOf("gold" to 1, "silver" to 2)
                kinds() shouldBe listOf("insert", "insert")
                added.isPersisted() shouldBe true
                added.badges.toList() shouldBe listOf(badge(dept, "gold", 1), badge(dept, "silver", 2))
            }
        }

        When("A unit of work adds it in a custom order") {
            perform("Add", Sorted) {
                val awarded: StoredDept = add { dept.award(badge(dept, "gold", 1)) }
                awarded
            }

            Then("The department and its badge are stored") {
                stored(dept) shouldBe listOf("gold" to 1)
            }
        }
    }

    Given("A stored department with three badges") {
        val dept = seeded("gold" to 1, "silver" to 2, "bronze" to 3)

        When("A unit of work changes one, revokes one and awards one") {
            val result = perform("Change", Registration) {
                update(dept) { award(badge(dept, "gold", 5)).revoke("silver").award(badge(dept, "iron", 4)) }
            }

            Then("The table holds what the department holds, and the untouched badge is not written") {
                stored(dept) shouldContainExactlyInAnyOrder listOf("gold" to 5, "bronze" to 3, "iron" to 4)
                kinds() shouldBe listOf("delete", "update", "insert")
                writes.statements.none { "'bronze'" in it } shouldBe true
                result.badges.toList() shouldContainExactlyInAnyOrder checkNotNull(aggregateRepo.find(dept.id()))
                    .badges.toList()
            }

            Then("The department the unit returned writes no badge when it is changed again") {
                writes.statements.clear()
                perform("Rename", Registration) { update(result) { rename("renamed-${dept.id().stringValue()}") } }
                writes.statements shouldBe listOf()
                checkNotNull(aggregateRepo.find(dept.id())).version() shouldBe version(3)
            }
        }

        When("A unit of work keeps it with notChanged") {
            perform("Keep", Registration) { notChanged(dept) }

            Then("No badge is written") {
                writes.statements shouldBe listOf()
                stored(dept) shouldContainExactlyInAnyOrder listOf("gold" to 1, "silver" to 2, "bronze" to 3)
            }
        }

        When("A guarded unit of work touches it") {
            uowx.execute(TestPrincipal, guarded("Touch", Registration) { touch(dept) }) { ChildParams }

            Then("Its version moves on, and no badge is written") {
                writes.statements shouldBe listOf()
                checkNotNull(aggregateRepo.find(dept.id())).version() shouldBe version(2)
            }
        }
    }

    Given("A stored department with one badge") {
        val dept = seeded("gold" to 1)

        When("A unit of work revokes it and awards it again at another level") {
            perform("Readd", Registration) { update(dept) { revoke("gold").award(badge(dept, "gold", 2)) } }

            Then("The badge is updated in place") {
                kinds() shouldBe listOf("update")
                stored(dept) shouldBe listOf("gold" to 2)
            }
        }

        When("A unit of work revokes it and awards it again as it was") {
            perform("Readd", Registration) { update(dept) { revoke("gold").award(badge(dept, "gold", 1)) } }

            Then("No badge is written") {
                writes.statements shouldBe listOf()
                stored(dept) shouldBe listOf("gold" to 1)
            }
        }

        When("A unit of work is overtaken by another one that awards a badge, and retries") {
            var attempts = 0
            perform("Slow", Registration) {
                val read = checkNotNull(aggregateRepo.find(dept.id()))
                if (attempts++ == 0) perform("Fast", Registration) { update(read) { award(badge(dept, "silver", 2)) } }
                update(read) { award(badge(dept, "bronze", 3)) }
            }

            Then("Its first write fails stale, and its retry writes on top of the other one") {
                attempts shouldBe 2
                stored(dept) shouldContainExactlyInAnyOrder listOf("gold" to 1, "silver" to 2, "bronze" to 3)
                checkNotNull(aggregateRepo.find(dept.id())).version() shouldBe version(3)
            }
        }

        When("A unit of work returns it with a badge awarded and registers something else") {
            val attempt = suspend {
                perform("Drop", Registration) {
                    add(Tag(randomUUID(), "team", "core"))
                    mutating { dept.award(badge(dept, "silver", 2)) }
                }
            }

            Then("The unit fails, and nothing is written") {
                shouldThrow<IllegalStateException> { attempt() }.message shouldBe "Unregistered changed model " +
                    "[${dept.id().stringValue()}] in the result: the write would be silently dropped"
                stored(dept) shouldBe listOf("gold" to 1)
            }
        }

        When("A guarded unit of work adds one of its badges as an entity of its own") {
            val attempt = suspend {
                uowx.execute(TestPrincipal, guarded("AddBadge", Registration) { add(badge(dept, "silver", 2)) }) {
                    ChildParams
                }
            }

            Then("The unit is refused") {
                shouldThrow<IllegalArgumentException> { attempt() }.message shouldBe "DeptBadge is owned by an " +
                    "aggregate: change it through the aggregate"
            }
        }
    }

    Given("Two departments that hold a badge of one name, and a badge repository whose key names the badge only") {
        val name = "narrow-${randomUUID()}"
        val first = seeded(name to 1)
        val second = seeded(name to 1)
        val narrow = executor(NarrowBadges(module.queryExecutor, module.dslContext))

        When("A unit of work revokes the badge of the first department") {
            val attempt = suspend {
                narrow.execute(TestPrincipal, unit("NarrowRevoke", Registration) { update(first) { revoke(name) } }) {
                    DummyUow.Params
                }
            }

            Then("The delete fails, and both departments keep their badge and their version") {
                shouldThrow<IllegalStateException> { attempt() }.message shouldBe "A DeptBadge key deleted 2 rows: " +
                    "an owned entity's key names exactly one row of its table, so it includes the owner's id"
                stored(first) shouldBe listOf(name to 1)
                stored(second) shouldBe listOf(name to 1)
                reload(first).version() shouldBe version(1)
                reload(second).version() shouldBe version(1)
            }
        }
    }

    Given("A stored department with two badges") {
        val dept = seeded("gold" to 1, "silver" to 2)

        When("A unit of work changes the level of one") {
            perform("Level", Registration) { update(dept) { award(badge(dept, "gold", 7)) } }

            Then("Only its row changes") {
                kinds() shouldBe listOf("update")
                stored(dept) shouldContainExactlyInAnyOrder listOf("gold" to 7, "silver" to 2)
            }
        }

        When("A unit of work revokes one") {
            perform("Revoke", Registration) { update(dept) { revoke("silver") } }

            Then("Only its row is deleted") {
                kinds() shouldBe listOf("delete")
                stored(dept) shouldBe listOf("gold" to 1)
            }
        }
    }

    Given("A stored department whose badge levels are unique") {
        val dept = seeded("x" to 3, "y" to 1)

        When("A unit of work revokes one badge and awards a new one at its level") {
            perform("Reuse", Registration) { update(dept) { revoke("x").award(badge(dept, "z", 3)) } }

            Then("Both are written") {
                stored(dept) shouldContainExactlyInAnyOrder listOf("y" to 1, "z" to 3)
            }
        }

        When("A unit of work revokes one badge and moves another to its level") {
            perform("Move", Registration) { update(dept) { revoke("x").award(badge(dept, "y", 3)) } }

            Then("Both are written") {
                stored(dept) shouldBe listOf("y" to 3)
            }
        }
    }

    Given("A stored department changed by a parent and a composed child") {
        val dept = seeded("gold" to 1)

        When("The child extends the instance the parent changed") {
            perform("Parent", Registration) {
                val awarded = update(dept) { award(badge(dept, "silver", 2)) }
                val child = unit("Child", Registration) { update(awarded) { award(badge(dept, "bronze", 3)) } }
                execute(child, TestPrincipal) { DummyUow.Params }
            }

            Then("Both badges are written") {
                stored(dept) shouldContainExactlyInAnyOrder listOf("gold" to 1, "silver" to 2, "bronze" to 3)
            }
        }

        When("The child reads the department again") {
            val attempt = suspend {
                perform("Parent", Registration) {
                    update(dept) { award(badge(dept, "silver", 2)) }
                    execute(
                        unit("Child", Registration) {
                            update(checkNotNull(aggregateRepo.find(dept.id()))) { award(badge(dept, "bronze", 3)) }
                        },
                        TestPrincipal,
                    ) { DummyUow.Params }
                }
            }

            Then("The merge fails, and nothing is written") {
                shouldThrow<IllegalStateException> { attempt() }.message shouldStartWith "Failed to merge changes " +
                    "for model [${dept.id().stringValue()}]"
                stored(dept) shouldBe listOf("gold" to 1)
            }
        }

        When("The child changes the badges without raising an event") {
            val attempt = suspend {
                perform("Parent", Registration) {
                    val awarded = update(dept) { award(badge(dept, "silver", 2)) }
                    execute(
                        unit("Child", Registration) { update(awarded.silentlyAward(badge(dept, "bronze", 3))) },
                        TestPrincipal,
                    ) { DummyUow.Params }
                }
            }

            Then("The child's update fails, naming the missing event") {
                shouldThrow<IllegalStateException> { attempt() }.message shouldBe "Aggregate " +
                    "[${dept.id().stringValue()}] changed the entities it owns on top of the existing change without " +
                    "raising an event: raise one in the mutator that changes them"
                stored(dept) shouldBe listOf("gold" to 1)
            }
        }
    }

    Given("Units of work that write departments in PersistOrder.Unspecified") {
        val dept = seeded("gold" to 1)
        val bare = seeded()

        When("One updates a department with badges and changes none of them") {
            val attempt = suspend { perform("Unordered", Unspecified) { update(dept) { rename("unordered") } } }

            Then("It is refused") {
                shouldThrow<IllegalStateException> { attempt() }.message shouldBe unordered("Unordered", dept)
                checkNotNull(aggregateRepo.find(dept.id())).name shouldBe dept.name
            }
        }

        When("One updates a department that holds no badge") {
            val attempt = suspend { perform("Unordered", Unspecified) { update(bare) { rename("unordered") } } }

            Then("It is refused") {
                shouldThrow<IllegalStateException> { attempt() }.message shouldBe unordered("Unordered", bare)
            }
        }

        When("One adds a new department that holds no badge") {
            val added = newDept()
            val attempt = suspend { perform("Unordered", Unspecified) { add(added) } }

            Then("It is refused") {
                shouldThrow<IllegalStateException> { attempt() }.message shouldBe unordered("Unordered", added)
                aggregateRepo.find(added.id()) shouldBe null
            }
        }

        When("One adds an aggregate that holds no entity and owns a new department") {
            val owned = newDept()
            val attempt = suspend { perform("Unordered", Unspecified) { add(newHolding(owned)) } }

            Then("It is refused for the department it owns") {
                shouldThrow<IllegalStateException> { attempt() }.message shouldBe unordered("Unordered", owned)
            }
        }

        When("The same update runs in registration order") {
            perform("Ordered", Registration) { update(dept) { rename("ordered-${dept.id().stringValue()}") } }

            Then("It is written") {
                checkNotNull(aggregateRepo.find(dept.id())).name shouldBe "ordered-${dept.id().stringValue()}"
            }
        }

        When("A child in PersistOrder.Unspecified awards a badge under a parent in registration order") {
            perform("Parent", Registration) {
                val child = unit("Child", Unspecified) { update(dept) { award(badge(dept, "silver", 2)) } }
                execute(child, TestPrincipal) { DummyUow.Params }
            }

            Then("The badge is written") {
                stored(dept) shouldContainExactlyInAnyOrder listOf("gold" to 1, "silver" to 2)
            }
        }

        When("A child in registration order awards a badge under a parent in PersistOrder.Unspecified") {
            val attempt = suspend {
                perform("UnorderedParent", Unspecified) {
                    execute(
                        unit("Child", Registration) { update(dept) { award(badge(dept, "silver", 2)) } },
                        TestPrincipal,
                    ) { DummyUow.Params }
                }
            }

            Then("The parent is refused") {
                shouldThrow<IllegalStateException> { attempt() }.message shouldBe unordered("UnorderedParent", dept)
                stored(dept) shouldBe listOf("gold" to 1)
            }
        }
    }

    Given("Chains whose units write departments in different orders") {
        val first = seeded("gold" to 1)
        val second = seeded("gold" to 1)
        val renamed = "first-${first.id().stringValue()}"
        val renameFirst = guarded("Ordered", Registration) { update(first) { rename(renamed) } }

        When("A unit in registration order is followed by one in PersistOrder.Unspecified that renames a department") {
            val attempt = suspend {
                uowx.compose(TestPrincipal, null)
                    .then(renameFirst) { ChildParams }
                    .then(guarded("Unordered", Unspecified) { update(second) { rename("second") } }) { ChildParams }
                    .execute()
            }

            Then("The chain is refused, naming the second unit") {
                shouldThrow<IllegalStateException> { attempt() }.message shouldBe unordered("Unordered", second)
                checkNotNull(aggregateRepo.find(first.id())).name shouldBe first.name
            }
        }

        When("A unit in registration order renames a department and one in PersistOrder.Unspecified adds an employee") {
            val tag = randomUUID().toString().take(8)
            val email = "$tag@razz.team"
            uowx.compose(TestPrincipal, null)
                .then(renameFirst) { ChildParams }
                .then(
                    guarded("Unordered", Unspecified) {
                        val hired: Employee = add { newEmployee(Name("Ada", tag), first.id(), email, BUBALEH) }
                        hired
                    },
                ) { ChildParams }
                .execute()

            Then("Both are written") {
                checkNotNull(aggregateRepo.find(first.id())).run {
                    name shouldBe renamed
                    employees.map { it.name } shouldBe listOf(Name("Ada", tag))
                }
            }
        }

        When("A step that runs no unit is followed by a unit in PersistOrder.Unspecified that renames a department") {
            val tag = randomUUID().toString().take(8)
            val email = "$tag@razz.team"
            val attempt = suspend {
                uowx.compose(TestPrincipal, null)
                    .then(
                        guarded("Hire", Unspecified) {
                            val hired: Employee = add { newEmployee(Name("Ada", tag), first.id(), email, BUBALEH) }
                            hired
                        },
                    ) { ChildParams }
                    .thenEach({ listOf<Int>() }, guarded("Each", Registration) { update(first) { rename("each") } }) {
                        ChildParams
                    }
                    .then(guarded("Unordered", Unspecified) { update(second) { rename("second") } }) { ChildParams }
                    .execute()
            }

            Then("The chain is refused, naming that unit") {
                shouldThrow<IllegalStateException> { attempt() }.message shouldBe unordered("Unordered", second)
            }
        }

        When("Two unguarded units award a badge each, the second to the department the first changed") {
            var handed: DeptAggregate<List<Employee>>? = null
            uowx.compose(TestPrincipal, null)
                .then(guarded("Silver", Registration) { update(first) { award(badge(first, "silver", 2)) } }) {
                    ChildParams
                }
                .then(
                    guarded("Bronze", Registration) {
                        update(checkNotNull(handed)) { award(badge(first, "bronze", 3)) }
                    },
                ) { awarded ->
                    handed = awarded
                    ChildParams
                }
                .execute()

            Then("Both badges are written with one write of the department") {
                stored(first) shouldContainExactlyInAnyOrder listOf("gold" to 1, "silver" to 2, "bronze" to 3)
                kinds() shouldBe listOf("insert", "insert")
                checkNotNull(aggregateRepo.find(first.id())).version() shouldBe version(2)
            }
        }

        When("Two guarded units award a badge each to one department") {
            var handed: DeptAggregate<List<Employee>>? = null
            val attempt = suspend {
                uowx.compose(TestPrincipal, null)
                    .then({ ctx -> AwardUnderProof(ctx, "Silver", "silver", 2) }) {
                        AwardParams(proven(TestProof(TestPrincipal, first) {}) { reload(first) })
                    }
                    .then({ ctx -> AwardHanded(ctx, "Bronze") { checkNotNull(handed) } }) { awarded ->
                        handed = awarded
                        ChildParams
                    }
                    .execute()
            }

            Then("The second unit is refused: the first one changed the department") {
                shouldThrow<ChainOverlapException> { attempt() }
                stored(first) shouldBe listOf("gold" to 1)
            }
        }
    }

    Given("A stored department whose type needs a proof") {
        val dept = seeded("gold" to 1)

        When("A guarded unit of work awards a badge to the department its proof reads") {
            uowx.execute(TestPrincipal, { ctx -> AwardUnderProof(ctx, "Award", "silver", 2) }) {
                AwardParams(proven(TestProof(TestPrincipal, dept) {}) { reload(dept) })
            }

            Then("The badge is written") {
                stored(dept) shouldContainExactlyInAnyOrder listOf("gold" to 1, "silver" to 2)
            }
        }

        When("A guarded unit of work awards a badge to the department it read without a proof") {
            val attempt = suspend {
                uowx.execute(TestPrincipal, { ctx -> AwardHanded(ctx, "Unproven") { dept } }) { ChildParams }
            }

            Then("The unit is refused, and nothing is written") {
                shouldThrow<IllegalStateException> { attempt() }.message shouldStartWith "Unproven may not update " +
                    "${dept.id().stringValue()}: the block did not read it from a Proven with model()"
                stored(dept) shouldBe listOf("gold" to 1)
            }
        }
    }
})

private object Sorted : PersistOrder.Custom {
    override fun compare(o1: Model<*, *>, o2: Model<*, *>) = 0
}

private val DepartmentsGuarded = Guarding(DeptAggregate::class)

private class Block<R : Any>(
    executionContext: ExecutionContext,
    private val uowName: String,
    order: PersistOrder,
    private val block: suspend ChangesDsl.() -> R,
) : UnitOfWork<TestPrincipal, DummyUow.Params, R>(executionContext, Configuration(persistOrder = order)) {

    override fun name() = uowName

    override suspend fun tryPerform(principal: TestPrincipal, params: DummyUow.Params) = changes(block)
}

private class GuardedBlock<R : Any>(
    executionContext: ExecutionContext,
    private val uowName: String,
    order: PersistOrder,
    private val block: suspend GuardedChangesDsl<TestProof<*>>.() -> R,
) : GuardedUnitOfWork<TestPrincipal, TestProof<*>, ChildParams, R>(
    executionContext,
    Configuration(retry = null, persistOrder = order),
    EmployeesGuarded,
    setOf(DeptAggregate::class),
) {

    override fun name() = uowName

    override suspend fun tryPerform(principal: TestPrincipal, params: ChildParams) = changes(block)
}

@Serializable
private data class AwardParams(
    val dept: Proven<TestProof<DeptAggregate<List<Employee>>>, DeptAggregate<List<Employee>>>,
) : UowParams<AwardParams> {
    override fun serialization() = serializer()
}

// Awards a badge to the department its proof reads.
private typealias StoredDept = DeptAggregate<List<Employee>>

private class AwardUnderProof(
    executionContext: ExecutionContext,
    private val uowName: String,
    private val badgeName: String,
    private val level: Int,
) : GuardedUnitOfWork<TestPrincipal, TestProof<StoredDept>, AwardParams, StoredDept>(
    executionContext,
    Configuration(retry = null),
    DepartmentsGuarded,
    setOf(),
) {

    override fun name() = uowName

    override suspend fun tryPerform(principal: TestPrincipal, params: AwardParams) = changes {
        update(params.dept.model()) { award(DeptBadge(id(), badgeName, level)) }
    }
}

// Awards a badge to a department it did not read through a proof.
private class AwardHanded(
    executionContext: ExecutionContext,
    private val uowName: String,
    private val dept: () -> DeptAggregate<List<Employee>>,
) : GuardedUnitOfWork<TestPrincipal, TestProof<StoredDept>, ChildParams, StoredDept>(
    executionContext,
    Configuration(retry = null),
    DepartmentsGuarded,
    setOf(),
) {

    override fun name() = uowName

    override suspend fun tryPerform(principal: TestPrincipal, params: ChildParams) = changes {
        update(dept()) { award(DeptBadge(id(), "bronze", 3)) }
    }
}

// A badge repository whose key condition names the badge only, so a key matches that badge in every department.
private class NarrowBadges(
    executor: QueryExecutor,
    dslContext: DSLContext,
) : JooqOwnedEntityRepository<DeptBadge, DeptBadge.Key, DeptBadgesRecord>(
    executor, dslContext, DEPT_BADGES, DeptBadge::class,
) {
    override fun toRecord(entity: DeptBadge) = DeptBadgesRecord(entity.departmentId.id, entity.name, entity.level)

    override fun fromRecord(record: DeptBadgesRecord) =
        DeptBadge(DepartmentId(record.departmentId), record.name, record.level)

    override fun keyCondition(key: DeptBadge.Key): Condition = DEPT_BADGES.NAME.eq(key.name)
}

// Records each write statement the badge repository runs, inlined, in run order.
private class BadgeWrites(private val delegate: QueryExecutor) : QueryExecutor by delegate {

    val statements: MutableList<String> = Collections.synchronizedList(mutableListOf())

    override suspend fun <RIN : Record, ROUT : Record> executeStore(
        dslContext: DSLContext,
        jooqQuery: StoreQuery<RIN>,
        table: Table<ROUT>,
        returning: Collection<Field<*>>?,
    ): List<ROUT> {
        statements += dslContext.renderInlined(jooqQuery)
        return delegate.executeStore(dslContext, jooqQuery, table, returning)
    }

    override suspend fun <R : Record> executeQuery(dslContext: DSLContext, jooqQuery: DMLQuery<R>): Int {
        statements += dslContext.renderInlined(jooqQuery)
        return delegate.executeQuery(dslContext, jooqQuery)
    }
}
