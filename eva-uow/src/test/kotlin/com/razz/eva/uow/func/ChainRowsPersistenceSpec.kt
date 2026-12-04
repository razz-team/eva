package com.razz.eva.uow.func

import com.razz.eva.IdempotencyKey
import com.razz.eva.IdempotencyKey.Companion.idempotencyKey
import com.razz.eva.domain.Department.OwnedDepartment
import com.razz.eva.domain.DepartmentEvent.OwnedDepartmentCreated
import com.razz.eva.domain.DepartmentId
import com.razz.eva.domain.EmployeeId
import com.razz.eva.domain.ModelState.NewState.Companion.newState
import com.razz.eva.domain.Ration.BUBALEH
import com.razz.eva.events.UowEvent
import com.razz.eva.persistence.ConnectionMode.REQUIRE_NEW
import com.razz.eva.persistence.PersistenceException
import com.razz.eva.persistence.PersistenceException.UniqueModelRecordViolationException
import com.razz.eva.persistence.PersistenceException.UniqueUowEventRecordViolationException
import com.razz.eva.uow.AddModel
import com.razz.eva.uow.ExecutionContext
import com.razz.eva.uow.PersistOrder
import com.razz.eva.uow.PersistedRow
import com.razz.eva.uow.TestPrincipal
import com.razz.eva.uow.UnitOfWorkExecutor
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.util.UUID
import java.util.UUID.randomUUID

/** A chain's rows on a database: each unit's own row, deduped as a standalone run's, and the failures it owns. */
class ChainRowsPersistenceSpec : PersistenceBaseSpec({

    val run = randomUUID().toString().take(8)
    val failures = mutableListOf<PersistenceException>()

    fun unit(uowName: String, order: PersistOrder = PersistOrder.Registration) = { ctx: ExecutionContext ->
        ChainedDepartmentUow(ctx, uowName, order, module.departmentRepo, failures)
    }
    fun adds(name: String, key: IdempotencyKey?, id: DepartmentId? = null) =
        ChainedDepartmentUow.Params(name, id?.id?.toString(), null, key)
    suspend fun stored(key: IdempotencyKey) = runCatching { module.eventQueries.getUowEvent(key) }.getOrNull()
    // the keys of the stored rows, in the order their inserts drew incremental query ids
    suspend fun rowOrder(keys: List<IdempotencyKey>): List<String?> {
        val rows = DSL.table(DSL.name("events", "uow_events"))
        val key = DSL.field(DSL.name("idempotency_key"), SQLDataType.VARCHAR)
        val select = module.dslContext.select(key)
            .from(rows)
            .where(key.`in`(keys.map { it.stringValue() }))
            .orderBy(DSL.field(DSL.name("incremental_query_id")))
        return module.queryExecutor.executeSelect(module.dslContext, select, select.asTable()).map { it.value1() }
    }
    suspend fun chain(uowx: UnitOfWorkExecutor, first: String, second: ChainedDepartmentUow.Params) =
        uowx.compose(TestPrincipal, null)
            .then(unit("ChainFirst")) { adds(first, idempotencyKey(first)) }
            .then(unit("ChainKeyed")) { second }
            .execute()

    Given("A keyed unit stored by a standalone run") {
        failures.clear()
        val key = idempotencyKey("keyed-$run")
        module.uowx.execute(TestPrincipal, unit("ChainKeyed")) { adds("standalone-$run", key) }

        When("A chain runs that unit with the same key after another unit") {
            val (first, keyed) = chain(module.uowx, "first-$run", adds("chained-$run", key))

            Then("The keyed unit answers from its onFailure, and the other unit's row commits with its own events") {
                keyed shouldBe "answered chained-$run"
                failures.single().shouldBeInstanceOf<UniqueUowEventRecordViolationException>()
                module.departmentRepo.findByName("chained-$run") shouldBe null
                val firstRow = checkNotNull(stored(idempotencyKey("first-$run")))
                firstRow.uowName.toString() shouldBe "ChainFirst"
                firstRow.modelEvents.map { it.first.modelId.toString() } shouldBe listOf(first)
                checkNotNull(stored(key)).modelEvents.map { it.first.modelId.toString() } shouldBe
                    listOf(checkNotNull(module.departmentRepo.findByName("standalone-$run")).id().stringValue())
            }
        }

        When("A chain runs it with that key in a later partition") {
            failures.clear()
            val (_, keyed) = chain(module.uowxInFuture, "future-$run", adds("future-chained-$run", key))

            Then("The partition trigger's violation drops the unit, and the other unit commits") {
                keyed shouldBe "answered future-chained-$run"
                failures.single().shouldBeInstanceOf<UniqueUowEventRecordViolationException>()
                checkNotNull(module.departmentRepo.findByName("future-$run"))
                module.departmentRepo.findByName("future-chained-$run") shouldBe null
            }
        }
    }

    Given("A chain that stored a keyed unit") {
        failures.clear()
        val key = idempotencyKey("chained-first-$run")
        chain(module.uowx, "before-$run", adds("chained-first-$run", key))

        When("The unit runs standalone with that key") {
            val answer = module.uowx.execute(TestPrincipal, unit("ChainKeyed")) { adds("standalone-after-$run", key) }

            Then("The standalone run answers from its onFailure") {
                answer shouldBe "answered standalone-after-$run"
                failures.single().shouldBeInstanceOf<UniqueUowEventRecordViolationException>()
                module.departmentRepo.findByName("standalone-after-$run") shouldBe null
            }
        }
    }

    for (order in listOf(PersistOrder.Registration, PersistOrder.Unspecified)) {
        Given("A keyed unit whose department id comes from its key, stored by a standalone run, in $order") {
            failures.clear()
            val key = idempotencyKey("derived-$order-$run")
            val id = DepartmentId(UUID.nameUUIDFromBytes(key.stringValue().toByteArray()))
            module.uowx.execute(TestPrincipal, unit("ChainKeyed", order)) { adds("derived-$order-$run", key, id) }
            val renamed = module.uowx.execute(TestPrincipal, unit("Renames", order)) {
                adds("to-rename-$order-$run", null)
            }

            When("A chain runs it again beside a unit that renames another department") {
                val (renaming, keyed) = module.uowx.compose(TestPrincipal, null)
                    .then(unit("Renames", order)) {
                        ChainedDepartmentUow.Params("renamed-$order-$run", null, renamed, null)
                    }
                    .then(unit("ChainKeyed", order)) { adds("derived-again-$order-$run", key, id) }
                    .execute()

                Then("The model's violation belongs to the keyed unit, which answers; the rename commits") {
                    keyed shouldBe "answered derived-again-$order-$run"
                    failures.single().shouldBeInstanceOf<UniqueModelRecordViolationException>()
                    renaming shouldBe renamed
                    checkNotNull(module.departmentRepo.findByName("renamed-$order-$run"))
                }
            }
        }
    }

    Given("A stored department name") {
        val taken = "taken-$run"
        module.uowx.execute(TestPrincipal, unit("Stores")) { adds(taken, null) }

        When("Two units add a department each under Unspecified, the second with the taken name") {
            failures.clear()
            val thrown = shouldThrow<UniqueModelRecordViolationException> {
                module.uowx.compose(TestPrincipal, null)
                    .then(unit("AddsFine", PersistOrder.Unspecified)) { adds("fine-$run", null) }
                    .then(unit("AddsTaken", PersistOrder.Unspecified)) { adds(taken, null) }
                    .execute()
            }

            Then("The batch names a model of either unit, so neither owns it: rethrown, and no onFailure runs") {
                thrown.constraintName shouldBe "departments_name_key"
                failures shouldBe listOf()
                module.departmentRepo.findByName("fine-$run") shouldBe null
            }
        }

        When("The same two units add them in registration order") {
            failures.clear()
            val (fine, answer) = module.uowx.compose(TestPrincipal, null)
                .then(unit("AddsFine")) { adds("fine-registered-$run", null) }
                .then(unit("AddsTaken")) { adds(taken, null) }
                .execute()

            Then("The violation names the second unit's model, which answers; the first commits") {
                answer shouldBe "answered $taken"
                failures.single().shouldBeInstanceOf<UniqueModelRecordViolationException>()
                checkNotNull(module.departmentRepo.findByName("fine-registered-$run")).id().stringValue() shouldBe fine
            }
        }
        When("Three units add a department each under Unspecified, the last with the taken name, told on failure") {
            failures.clear()
            val told = mutableListOf<List<String>>()
            var toldEx: Exception? = null
            var storedWhenTold: Any? = "not told"
            val thrown = shouldThrow<UniqueModelRecordViolationException> {
                module.uowx.compose(TestPrincipal, null)
                    .then(unit("TellsFirst", PersistOrder.Unspecified)) { adds("tells-1-$run", null) }
                    .then(unit("TellsSecond", PersistOrder.Unspecified)) { adds("tells-2-$run", null) }
                    .then(unit("TellsTaken", PersistOrder.Unspecified)) { adds(taken, null) }
                    .execute { units, ex ->
                        told += units.map { "${it.name}:${(it.params as ChainedDepartmentUow.Params).name}" }
                        toldEx = ex
                        storedWhenTold = module.departmentRepo.findByName("tells-1-$run")
                    }
            }

            Then("The listener gets the three units and the exception thrown, after the write rolled back") {
                told shouldBe listOf(listOf("TellsFirst:tells-1-$run", "TellsSecond:tells-2-$run", "TellsTaken:$taken"))
                toldEx shouldBeSameInstanceAs thrown
                storedWhenTold shouldBe null
                failures shouldBe listOf()
            }
        }
    }

    Given("Three keyed units under Unspecified") {
        val keys = (1..3).map { idempotencyKey("ordered-$it-$run") }

        When("A chain writes them") {
            module.uowx.compose(TestPrincipal, null)
                .then(unit("OrderedFirst", PersistOrder.Unspecified)) { adds("ordered-1-$run", keys[0]) }
                .then(unit("OrderedSecond", PersistOrder.Unspecified)) { adds("ordered-2-$run", keys[1]) }
                .then(unit("OrderedThird", PersistOrder.Unspecified)) { adds("ordered-3-$run", keys[2]) }
                .execute()

            Then("The rows are inserted in run order") {
                rowOrder(keys) shouldBe keys.map { it.stringValue() }
            }
        }
    }

    Given("Two rows in one write, the second with a key stored already") {
        val storedKey = idempotencyKey("rows-stored-$run")
        module.uowx.execute(TestPrincipal, unit("RowsSecond")) { adds("rows-stored-$run", storedKey) }
        val freshKey = idempotencyKey("rows-fresh-$run")
        val id = DepartmentId(randomUUID())
        val boss = EmployeeId(randomUUID())
        val department = OwnedDepartment(
            id, "rows-model-$run", boss, 1, BUBALEH,
            newState(OwnedDepartmentCreated(id, "rows-model-$run", boss, 1, BUBALEH)),
        )

        When("The write runs") {
            val thrown = shouldThrow<UniqueUowEventRecordViolationException> {
                module.persisting.persist(
                    rows = listOf(
                        PersistedRow(UowEvent.Id.random(), "RowsFirst", adds("rows-fresh-$run", freshKey), listOf()),
                        PersistedRow(UowEvent.Id.random(), "RowsSecond", adds("rows-second-$run", storedKey), listOf()),
                    ),
                    principal = TestPrincipal,
                    modelChanges = listOf(AddModel(department)),
                    entityChanges = listOf(),
                    now = module.now,
                    persistOrder = PersistOrder.Registration,
                    connectionMode = REQUIRE_NEW,
                )
            }

            Then("Nothing of it is stored: not the first row, not the model") {
                thrown.uowName shouldBe "RowsSecond"
                stored(freshKey) shouldBe null
                module.departmentRepo.findByName("rows-model-$run") shouldBe null
            }
        }
    }
})
