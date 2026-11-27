package com.razz.eva.uow.verify

import com.razz.eva.domain.Model
import com.razz.eva.domain.TestModel
import com.razz.eva.domain.TestModel.CreatedTestModel
import com.razz.eva.domain.TestModel.Factory.createdTestModel
import com.razz.eva.domain.TestModel.Factory.existingCreatedTestModel
import com.razz.eva.domain.TestModelEvent.TestModelCreated
import com.razz.eva.domain.TestModelEvent.TestModelStatusChanged
import com.razz.eva.domain.TestModelId.Companion.randomTestModelId
import com.razz.eva.domain.Version.Companion.V1
import com.razz.eva.uow.BaseUnitOfWork.Configuration
import com.razz.eva.uow.ChangesAccumulator
import com.razz.eva.uow.Clocks.fixedUTC
import com.razz.eva.uow.Clocks.millisUTC
import com.razz.eva.uow.ExecutionContext
import com.razz.eva.uow.PersistOrder
import com.razz.eva.uow.TestPrincipal
import com.razz.eva.uow.composable.DummyUow
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.opentelemetry.api.OpenTelemetry
import com.razz.eva.uow.composable.UnitOfWork as ComposableUnitOfWork
import com.razz.eva.uow.PersistOrder.Registration

// Test models by param2, ascending.
private data object ByParam2 : PersistOrder.Custom {
    override fun compare(a: Model<*, *>, b: Model<*, *>): Int =
        (a as CreatedTestModel).param2.compareTo((b as CreatedTestModel).param2)
}

class UowSpecVerifySpec : BehaviorSpec({

    val executionContext = ExecutionContext(fixedUTC(millisUTC().instant()), OpenTelemetry.noop())

    val equalityAware = object : EqualityVerifierAware {
        override val equalityVerifier = object : EqualityVerifier {
            override fun <T> verify(expected: T, actual: T) {
                expected shouldBe actual
            }
        }
    }

    Given("A change adding a new model, returned by the unit of work") {
        val added = createdTestModel("MLG", 420)
        val changes = ChangesAccumulator().apply { adding(added) }.withResult(added, null, Registration)

        When("addsAndReturns verifies with a block that counts its own invocations") {
            var invocations = 0
            changes verifyInOrder {
                addsAndReturns<TestModel> { invocations++ }
                emits<TestModelCreated> { }
            }

            Then("The block ran exactly once") {
                invocations shouldBe 1
            }
        }

        When("addsAndReturns is given an id and a block that counts its own invocations") {
            var invocations = 0
            with(equalityAware) {
                changes verifyInOrder {
                    addsAndReturns<TestModel>(added.id()) { invocations++ }
                    emits<TestModelCreated> { }
                }
            }

            Then("The block ran exactly once") {
                invocations shouldBe 1
            }
        }

        When("The verify block nests emits and the change raises a single event") {
            val verifying = {
                changes verifyInOrder {
                    addsAndReturns<TestModel> {
                        emits<TestModelCreated> {
                            testModelId shouldBe added.id()
                        }
                    }
                }
            }

            Then("Nested emits consumes the event and the spec ends clean") {
                verifying()
            }
        }

        When("The verify block does not hold") {
            val verifying = {
                changes verifyInOrder {
                    addsAndReturns<TestModel> { status() shouldBe null }
                    emits<TestModelCreated> { }
                }
            }

            Then("The block failure surfaces") {
                shouldThrow<AssertionError>(verifying)
            }
        }

        When("addsAndReturns is given an id that does not match") {
            val verifying = {
                with(equalityAware) {
                    changes verifyInOrder {
                        addsAndReturns<TestModel>(randomTestModelId()) { }
                        emits<TestModelCreated> { }
                    }
                }
            }

            Then("The id mismatch surfaces") {
                shouldThrow<AssertionError>(verifying)
            }
        }
    }

    Given("A change raising two events, verified with a single nested emits") {
        val added = createdTestModel("MLG", 420).activate()
        val changes = ChangesAccumulator().apply { adding(added) }.withResult(added, null, Registration)

        When("The verify block asserts only the first of the two events") {
            val verifying = {
                changes verifyInOrder {
                    addsAndReturns<TestModel> { emits<TestModelCreated> { } }
                }
            }

            Then("The unasserted event is reported, naming it and the one-emits-per-event rule") {
                val exception = shouldThrow<IllegalStateException>(verifying)
                exception.message shouldContain "No more events expected"
                exception.message shouldContain "TestModelStatusChanged"
                exception.message shouldContain "its own emits call"
            }
        }

        When("The verify block asserts both events") {
            val verifying = {
                changes verifyInOrder {
                    addsAndReturns<TestModel> {
                        emits<TestModelCreated> { }
                        emits<TestModelStatusChanged> { }
                    }
                }
            }

            Then("The spec ends clean") {
                verifying()
            }
        }
    }

    Given("A change updating a model, returned by the unit of work") {
        val updated = existingCreatedTestModel(randomTestModelId(), "noscope", 360, V1).activate()
        val changes = ChangesAccumulator().apply { updating(updated) }.withResult(updated, null, Registration)

        When("updatesAndReturns verifies with a block that counts its own invocations") {
            var invocations = 0
            changes verifyInOrder {
                updatesAndReturns<TestModel> { invocations++ }
                emits<TestModelStatusChanged> { }
            }

            Then("The block ran exactly once") {
                invocations shouldBe 1
            }
        }

        When("updatesAndReturns is given an id and a block that counts its own invocations") {
            var invocations = 0
            with(equalityAware) {
                changes verifyInOrder {
                    updatesAndReturns<TestModel>(updated.id()) { invocations++ }
                    emits<TestModelStatusChanged> { }
                }
            }

            Then("The block ran exactly once") {
                invocations shouldBe 1
            }
        }

        When("The verify block nests emits and the change raises a single event") {
            val verifying = {
                changes verifyInOrder {
                    updatesAndReturns<TestModel> {
                        emits<TestModelStatusChanged> {
                            testModelId shouldBe updated.id()
                        }
                    }
                }
            }

            Then("Nested emits consumes the event and the spec ends clean") {
                verifying()
            }
        }

        When("The verify block does not hold") {
            val verifying = {
                changes verifyInOrder {
                    updatesAndReturns<TestModel> { status() shouldBe null }
                    emits<TestModelStatusChanged> { }
                }
            }

            Then("The block failure surfaces") {
                shouldThrow<AssertionError>(verifying)
            }
        }

        When("updatesAndReturns is given an id that does not match") {
            val verifying = {
                with(equalityAware) {
                    changes verifyInOrder {
                        updatesAndReturns<TestModel>(randomTestModelId()) { }
                        emits<TestModelStatusChanged> { }
                    }
                }
            }

            Then("The id mismatch surfaces") {
                shouldThrow<AssertionError>(verifying)
            }
        }
    }

    Given("A composed unit of work whose parent merges a newer instance over the child's change") {
        val seed = createdTestModel("MLG", 420)
        val child = { exCtx: ExecutionContext ->
            object : ComposableUnitOfWork<TestPrincipal, DummyUow.Params, TestModel>(exCtx) {
                override suspend fun tryPerform(principal: TestPrincipal, params: DummyUow.Params) = changes {
                    add(seed)
                }
            }
        }

        When("The parent returns the instance the child registered, superseded by the merge") {
            val parent = object : DummyUow<TestModel>(executionContext) {
                override suspend fun tryPerform(principal: TestPrincipal, params: Params) = changes {
                    val added = execute(child, principal) { DummyUow.Params }
                    update((added as TestModel.CreatedTestModel).activate())
                    added
                }
            }

            Then("The result is accepted: same id, and the change carries the result's events") {
                val changes = parent.tryPerform(TestPrincipal, DummyUow.Params)
                changes verifyInOrder {
                    addsAndReturns<TestModel> { id() shouldBe seed.id() }
                    emits<TestModelCreated> { }
                    emits<TestModelStatusChanged> { }
                }
            }
        }

        When("The parent seeds its result with roundtrip before the merge") {
            val parent = object : DummyUow<TestModel>(executionContext) {
                override suspend fun tryPerform(principal: TestPrincipal, params: Params) = changes {
                    val added = execute(child, principal) { DummyUow.Params }
                    val roundtripped = roundtrip { p -> p(added) }
                    update((added as TestModel.CreatedTestModel).activate())
                    roundtripped
                }
            }

            Then("The stale roundtrip seed is accepted") {
                val changes = parent.tryPerform(TestPrincipal, DummyUow.Params)
                changes verifyInOrder {
                    addsAndReturns<TestModel> { id() shouldBe seed.id() }
                    emits<TestModelCreated> { }
                    emits<TestModelStatusChanged> { }
                }
            }
        }
    }

    Given("A unit of work adding a model and returning it through roundtrip") {
        val added = createdTestModel("MLG", 420)
        val uow = object : DummyUow<TestModel>(executionContext) {
            override suspend fun tryPerform(principal: TestPrincipal, params: Params) = changes {
                add(added)
                roundtrip { p -> p(added) }
            }
        }

        When("addsAndReturns verifies the change") {
            Then("The roundtrip seed is accepted") {
                val changes = uow.tryPerform(TestPrincipal, DummyUow.Params)
                changes verifyInOrder {
                    addsAndReturns<TestModel> { id() shouldBe added.id() }
                    emits<TestModelCreated> { }
                }
            }
        }
    }

    Given("A change whose result carries a mutation that was never registered") {
        val added = createdTestModel("MLG", 420)
        val changes = ChangesAccumulator().apply {
            adding(added)
        }.withResult(added.changeParam1("NOT REGISTERED"), null, Registration)

        When("addsAndReturns verifies the change") {
            val verifying = {
                changes verifyInOrder {
                    addsAndReturns<TestModel> { }
                    emits<TestModelCreated> { }
                }
            }

            Then("The unregistered events are named on both sides") {
                val exception = shouldThrow<IllegalStateException>(verifying)
                exception.message shouldContain "carries events the change does not"
                exception.message shouldContain added.id().stringValue()
                exception.message shouldContain "The change holds [TestModelCreated]"
                exception.message shouldContain "the result holds [TestModelCreated, TestModelEvent1]"
            }
        }
    }

    Given("A change whose result has the same id but a different history") {
        val id = randomTestModelId()
        val updated = existingCreatedTestModel(id, "noscope", 360, V1).activate()
        val divergent = existingCreatedTestModel(id, "noscope", 360, V1).activate()
        val changes = ChangesAccumulator().apply { updating(updated) }.withResult(divergent, null, Registration)

        When("updatesAndReturns verifies the change") {
            val verifying = {
                changes verifyInOrder {
                    updatesAndReturns<TestModel> { }
                    emits<TestModelStatusChanged> { }
                }
            }

            Then("The divergent history is reported") {
                val exception = shouldThrow<IllegalStateException>(verifying)
                exception.message shouldContain "carries a different history"
                exception.message shouldContain id.stringValue()
            }
        }
    }

    Given("A change whose result is an unrelated model of the same type") {
        val added = createdTestModel("MLG", 420)
        // persisted, not new: the executor refuses an unregistered NEW model in a result, so a real UoW
        // could never hand the verify DSL the id mismatch this pins
        val unrelated = existingCreatedTestModel(randomTestModelId(), "MLG", 420, V1)
        val changes = ChangesAccumulator().apply { adding(added) }.withResult(unrelated, null, Registration)

        When("addsAndReturns verifies the change") {
            val verifying = {
                changes verifyInOrder {
                    addsAndReturns<TestModel> { }
                    emits<TestModelCreated> { }
                }
            }

            Then("Both ids and states are reported, pointing at verify order") {
                val exception = shouldThrow<IllegalStateException>(verifying)
                exception.message shouldContain "the ids differ"
                exception.message shouldContain added.id().stringValue()
                exception.message shouldContain unrelated.id().stringValue()
                exception.message shouldContain "CreatedTestModel[id = "
                exception.message shouldContain "new, version = 0, events = [TestModelCreated]"
                exception.message shouldContain "same order as the registered changes"
            }
        }
    }

    Given("A change whose result is null") {
        val added = createdTestModel("MLG", 420)
        val changes = ChangesAccumulator().apply { adding(added) }.withResult<Any?>(null, null, Registration)

        When("addsAndReturns verifies the change") {
            val verifying = {
                changes verifyInOrder {
                    addsAndReturns<TestModel> { }
                    emits<TestModelCreated> { }
                }
            }

            Then("The result is reported as not being a model at all") {
                val exception = shouldThrow<IllegalStateException>(verifying)
                exception.message shouldContain "Result is not a model at all"
                exception.message shouldContain added.id().stringValue()
                exception.message shouldContain "Result was [null]"
            }
        }
    }

    Given("A change whose result is neither a model nor of the right id") {
        val added = createdTestModel("MLG", 420)
        val changes = ChangesAccumulator().apply { adding(added) }.withResult(added.id(), null, Registration)

        When("addsAndReturns is given a mismatching id as well") {
            val verifying = {
                with(equalityAware) {
                    changes verifyInOrder {
                        addsAndReturns<TestModel>(randomTestModelId()) { }
                        emits<TestModelCreated> { }
                    }
                }
            }

            Then("The id check runs first, so the id mismatch is what surfaces") {
                shouldThrow<AssertionError>(verifying)
            }
        }

        When("addsAndReturns is given the matching id") {
            val verifying = {
                with(equalityAware) {
                    changes verifyInOrder {
                        addsAndReturns<TestModel>(added.id()) { }
                        emits<TestModelCreated> { }
                    }
                }
            }

            Then("The result is reported as not being a model at all, naming its type") {
                val exception = shouldThrow<IllegalStateException>(verifying)
                exception.message shouldContain "Result is not a model at all"
                exception.message shouldContain "Result was [TestModelId:"
            }
        }
    }

    Given("A unit of work that writes in a custom order") {
        val second = createdTestModel("second", 2)
        val first = createdTestModel("first", 1)
        fun uow(order: PersistOrder, ctx: ExecutionContext) =
            object : ComposableUnitOfWork<TestPrincipal, DummyUow.Params, String>(
                ctx,
                Configuration(persistOrder = order),
            ) {
                override suspend fun tryPerform(principal: TestPrincipal, params: DummyUow.Params) = changes {
                    add(second)
                    add(first)
                    "added"
                }
            }
        val changes = uow(ByParam2, executionContext).tryPerform(TestPrincipal, DummyUow.Params)

        When("The spec lists the rows in write order and the events in registration order") {
            changes verifyInOrder {
                adds<CreatedTestModel> { param2 shouldBe 1 }
                adds<CreatedTestModel> { param2 shouldBe 2 }
                emits<TestModelCreated> { testModelId shouldBe second.id() }
                emits<TestModelCreated> { testModelId shouldBe first.id() }
                returnsEq("added")
            }

            Then("The spec passes") { }
        }

        When("The spec lists the rows in registration order") {
            val ex = shouldThrow<AssertionError> {
                changes verifyInOrder {
                    adds<CreatedTestModel> { param2 shouldBe 2 }
                    adds<CreatedTestModel> { param2 shouldBe 1 }
                    emits<TestModelCreated> { testModelId shouldBe second.id() }
                    emits<TestModelCreated> { testModelId shouldBe first.id() }
                    returnsEq("added")
                }
            }

            Then("The spec fails on the first row") {
                checkNotNull(ex.message) shouldContain "expected:<2L> but was:<1L>"
            }
        }

        When("The spec lists the events in write order") {
            val ex = shouldThrow<AssertionError> {
                changes verifyInOrder {
                    adds<CreatedTestModel> { param2 shouldBe 1 }
                    adds<CreatedTestModel> { param2 shouldBe 2 }
                    emits<TestModelCreated> { testModelId shouldBe first.id() }
                    emits<TestModelCreated> { testModelId shouldBe second.id() }
                    returnsEq("added")
                }
            }

            Then("The spec fails on the first event") {
                checkNotNull(ex.message) shouldContain first.id().toString()
            }
        }

        When("The unit of work promises no order") {
            val unspecified = uow(PersistOrder.Unspecified, executionContext).tryPerform(TestPrincipal, DummyUow.Params)

            Then("The spec checks the rows as registered") {
                unspecified verifyInOrder {
                    adds<CreatedTestModel> { param2 shouldBe 2 }
                    adds<CreatedTestModel> { param2 shouldBe 1 }
                    emits<TestModelCreated> { testModelId shouldBe second.id() }
                    emits<TestModelCreated> { testModelId shouldBe first.id() }
                    returnsEq("added")
                }
            }
        }

        When("A parent in registration order composes it") {
            val parent = object : ComposableUnitOfWork<TestPrincipal, DummyUow.Params, String>(executionContext) {
                override suspend fun tryPerform(principal: TestPrincipal, params: DummyUow.Params) = changes {
                    add(createdTestModel("parent", 3))
                    execute({ ctx -> uow(ByParam2, ctx) }, principal) { DummyUow.Params }
                }
            }

            Then("The parent's spec sees the rows of the whole tree in the child's order") {
                parent.tryPerform(TestPrincipal, DummyUow.Params) verifyInOrder {
                    adds<CreatedTestModel> { param2 shouldBe 1 }
                    adds<CreatedTestModel> { param2 shouldBe 2 }
                    adds<CreatedTestModel> { param2 shouldBe 3 }
                    emits<TestModelCreated> { }
                    emits<TestModelCreated> { testModelId shouldBe second.id() }
                    emits<TestModelCreated> { testModelId shouldBe first.id() }
                    returnsEq("added")
                }
            }
        }
    }

    Given("A change touching a stored model") {
        val kept = existingCreatedTestModel(randomTestModelId(), "kept", 7, V1)
        val changes = ChangesAccumulator().apply { touching(kept) }.withResult("touched", null, Registration)

        When("touches verifies it") {
            var seen: TestModel? = null
            changes verifyInOrder {
                touches<TestModel> { seen = this }
                returnsEq("touched")
            }

            Then("The block saw the touched model, which raised no event") {
                seen shouldBe kept
            }
        }

        When("Nothing verifies the touch") {
            val verifying = { changes verifyInOrder { returnsEq("touched") } }

            Then("verifyEnd fails on the touch left over") {
                shouldThrow<IllegalStateException>(verifying).message shouldContain
                    "No more model changes expected, but still present: [TouchModel(model="
            }
        }

        When("updates is asked for the touch") {
            val verifying = { changes verifyInOrder { updates<TestModel> { } } }

            Then("It fails, naming the touch it found") {
                shouldThrow<IllegalStateException>(verifying).message shouldContain
                    "Expecting [UpdateModel] was [TouchModel(model="
            }
        }
    }
})
