package com.razz.eva.uow

import com.razz.eva.domain.Department.OwnedDepartment
import com.razz.eva.domain.DepartmentEvent.OwnedDepartmentCreated
import com.razz.eva.domain.DepartmentId
import com.razz.eva.domain.DepartmentId.Companion.randomDepartmentId
import com.razz.eva.domain.EmployeeId
import com.razz.eva.domain.ModelState.NewState.Companion.newState
import com.razz.eva.domain.ModelState.PersistentState.Companion.persistentState
import com.razz.eva.domain.Ration
import com.razz.eva.domain.RationAllocation
import com.razz.eva.domain.Tag
import com.razz.eva.domain.Version.Companion.V1
import com.razz.eva.events.UowEvent
import com.razz.eva.persistence.ConnectionMode.REQUIRE_EXISTING
import com.razz.eva.persistence.ConnectionMode.REQUIRE_NEW
import com.razz.eva.persistence.PersistenceException.ModelRecordConstraintViolationException
import com.razz.eva.persistence.PersistenceException.StaleRecordException
import com.razz.eva.persistence.PersistenceException.UniqueModelRecordViolationException
import com.razz.eva.persistence.PersistenceException.UniqueUowEventRecordViolationException
import com.razz.eva.persistence.PrimaryConnectionRequiredFlag
import com.razz.eva.persistence.WithCtxConnectionTransactionManager
import com.razz.eva.repository.DeletableEntityRepository
import com.razz.eva.repository.EntityRepos
import com.razz.eva.repository.EntityRepository
import com.razz.eva.repository.ModelRepos
import com.razz.eva.repository.ModelRepository
import com.razz.eva.repository.hasEntityRepo
import com.razz.eva.repository.hasRepo
import com.razz.eva.test.tracing.OpenTelemetryTestConfiguration
import com.razz.eva.uow.BaseUnitOfWork.Configuration
import com.razz.eva.uow.Clocks.fixedUTC
import com.razz.eva.uow.params.kotlinx.KotlinxParamsSerializer
import com.razz.eva.uow.CreateDepartmentUow.Params
import com.razz.eva.uow.Retry.StaleRecordFixedRetry
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.IsolationMode.InstancePerLeaf
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain as shouldContainText
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader
import java.time.Duration.ofMillis
import java.time.Instant.ofEpochMilli
import java.util.*
import com.razz.eva.uow.composable.DummyUow as ComposableDummyUow
import com.razz.eva.uow.composable.DummyUow
import com.razz.eva.uow.composable.UnitOfWork as ComposableUnitOfWork
import kotlin.reflect.KClass
import kotlinx.coroutines.withContext
import java.time.InstantSource

class UnitOfWorkExecutorSpec : BehaviorSpec({

    isolationMode = InstancePerLeaf

    val clock = fixedUTC(ofEpochMilli(0))
    val departmentId = randomDepartmentId()
    val bossId = EmployeeId(UUID.randomUUID())
    val department = OwnedDepartment(
        id = departmentId,
        name = "KazahDepartment",
        headcount = 1,
        ration = Ration.BUBALEH,
        boss = bossId,
        modelState = newState(
            OwnedDepartmentCreated(
                departmentId = departmentId,
                name = "KazahDepartment",
                headcount = 1,
                ration = Ration.BUBALEH,
                boss = bossId,
            ),
        ),
    )

    Given("Params for UnitOfWork are defined") {
        val depId = DepartmentId(UUID.fromString("dd9a8b72-a473-4419-a49d-b718ea6e8e38"))
        val params = Params(
            boss = bossId,
            departmentName = "KazahDepartment",
            ration = Ration.BUBALEH,
        )

        And("Factory which reads connection context") {
            @Suppress("UNCHECKED_CAST") val factories = listOf(
                (DummyUow::class as KClass<DummyUow<String>>) withFactory {
                    object : DummyUow<String>(it) {
                        override suspend fun tryPerform(
                            principal: TestPrincipal,
                            params: Params,
                        ) = if (kotlin.coroutines.coroutineContext[PrimaryConnectionRequiredFlag] == null) {
                            noChanges("null")
                        } else {
                            noChanges("not null")
                        }
                    }
                },
            )
            val uowx = UnitOfWorkExecutor(
                factories,
                Persisting(
                    transactionManager = WithCtxConnectionTransactionManager(),
                    modelRepos = ModelRepos(),
                    entityRepos = EntityRepos(),
                    eventRepository = DummyEventRepository(),
                    paramsSerializer = KotlinxParamsSerializer(),
                ),
                clock,
                OpenTelemetry.noop(),
            )

            When("UnitOfWorkExecutor executes Uow") {
                val observedContext = uowx
                    .execute((DummyUow::class as KClass<DummyUow<String>>), TestPrincipal) { DummyUow.Params }

                Then("Uow observed connection context") {
                    observedContext shouldBe "not null"
                }
            }

            When("UnitOfWorkExecutor builds the params") {
                val mirror = PrimaryFlagMirror()
                val outside = withContext(mirror) { mirror.isFlagged() }
                var inParams: Boolean? = null
                withContext(mirror) {
                    uowx.execute((DummyUow::class as KClass<DummyUow<String>>), TestPrincipal) {
                        inParams = mirror.isFlagged()
                        DummyUow.Params
                    }
                }

                Then("the params lambda ran with the primary connection flag") {
                    outside shouldBe false
                    inParams shouldBe true
                }
            }
        }

        And("Factory which acquires connections during perform") {
            val txnManager = WithCtxConnectionTransactionManager()
            @Suppress("UNCHECKED_CAST") val factories = listOf(
                (DummyUow::class as KClass<DummyUow<String>>) withFactory {
                    object : DummyUow<String>(it) {
                        override suspend fun tryPerform(
                            principal: TestPrincipal,
                            params: Params,
                        ): Changes<String> {
                            txnManager.withConnection { }
                            txnManager.withConnection { }
                            return noChanges("acquired")
                        }
                    }
                },
            )
            val metricReader = InMemoryMetricReader.create()
            val uowx = UnitOfWorkExecutor(
                factories,
                Persisting(
                    transactionManager = txnManager,
                    modelRepos = ModelRepos(),
                    entityRepos = EntityRepos(),
                    eventRepository = DummyEventRepository(),
                    paramsSerializer = KotlinxParamsSerializer(),
                ),
                clock,
                OpenTelemetryTestConfiguration.create(metricReader = metricReader),
            )

            When("UnitOfWorkExecutor executes Uow") {
                uowx.execute((DummyUow::class as KClass<DummyUow<String>>), TestPrincipal) { DummyUow.Params }

                Then("Both perform reads are counted, the flush acquisition outside perform is not") {
                    metricReader.acquisitionsSum() shouldBe 2
                }
            }
        }

        var tick = ofEpochMilli(0)
        val crawlingInstant = InstantSource {
            val tock = tick.plusMillis(1)
            tick = tock.plusMillis(1)
            tock
        }

        And("Factory which reads clock value") {
            val factories = listOf(
                (DummyUow::class as KClass<DummyUow<String>>) withFactory {
                    object : DummyUow<String>(it) {
                        override suspend fun tryPerform(
                            principal: TestPrincipal,
                            params: Params,
                        ): Changes<String> {
                            val i = this.clock.instant()
                            return noChanges(i.toEpochMilli().toString())
                        }
                    }
                },
            )

            When("UnitOfWorkExecutor created and frozen clock passed to persisting") {
                var execution = 0
                val eventRepo = DummyEventRepository { uowEvent ->
                    when (execution++) {
                        0 -> {
                            uowEvent.occurredAt shouldBe ofEpochMilli(1)
                            throw StaleRecordException(randomDepartmentId(), "department")
                        }
                        1 -> {
                            uowEvent.occurredAt shouldBe ofEpochMilli(3)
                        }
                        else -> throw IllegalStateException()
                    }
                }
                val txnManager = WithCtxConnectionTransactionManager()
                val uowx = UnitOfWorkExecutor(
                    factories,
                    Persisting(
                        transactionManager = txnManager,
                        modelRepos = ModelRepos(),
                        entityRepos = EntityRepos(),
                        eventRepository = eventRepo,
                        paramsSerializer = KotlinxParamsSerializer(),
                    ),
                    crawlingInstant,
                    OpenTelemetry.noop(),
                )

                Then("Clock property wasn't called") {
                    tick shouldBe ofEpochMilli(0)
                }

                And("UnitOfWorkExecutor executes Uow") {
                    val observedMilli = uowx
                        .execute((DummyUow::class as KClass<DummyUow<String>>), TestPrincipal) { DummyUow.Params }

                    Then("Uow observed frozen clock twice") {
                        observedMilli shouldBe "3"
                    }

                    And("Clock fabric was called two times due to retries") {
                        tick shouldBe ofEpochMilli(4)
                    }
                }
            }
        }

        And("Ad hoc factory") {
            val factory = { exCtx: ExecutionContext ->
                object : DummyUow<String>(exCtx) {
                    override suspend fun tryPerform(
                        principal: TestPrincipal,
                        params: Params,
                    ) = noChanges("Success")
                }
            }

            When("UnitOfWorkExecutor created without factories") {
                val uowx = UnitOfWorkExecutor(
                    listOf(),
                    Persisting(
                        transactionManager = WithCtxConnectionTransactionManager(),
                        modelRepos = ModelRepos(),
                        entityRepos = EntityRepos(),
                        eventRepository = DummyEventRepository(),
                        paramsSerializer = KotlinxParamsSerializer(),
                    ),
                    clock,
                    OpenTelemetry.noop(),
                )

                And("UnitOfWorkExecutor executes Uow") {
                    val result = uowx.execute(TestPrincipal, factory) { DummyUow.Params }

                    Then("Result should be Success") {
                        result shouldBe "Success"
                    }
                }
            }
        }

        And("Ad hoc factory with entity changes") {
            val tag = Tag.environmentTag(departmentId.id, "production")
            val allocation = RationAllocation.todayAllocation(bossId, Ration.BUBALEH, 3)

            val factory = { exCtx: ExecutionContext ->
                object : ComposableUnitOfWork<TestPrincipal, DummyUow.Params, String>(exCtx) {
                    override suspend fun tryPerform(
                        principal: TestPrincipal,
                        params: DummyUow.Params,
                    ) = changes {
                        add(tag)
                        add(allocation)
                        "Success with entities"
                    }
                }
            }

            When("UnitOfWorkExecutor created with entity repos") {
                @Suppress("UNCHECKED_CAST")
                val tagRepo = mockk<DeletableEntityRepository<Tag>>(relaxed = true)
                @Suppress("UNCHECKED_CAST")
                val allocationRepo = mockk<EntityRepository<RationAllocation>>(relaxed = true)

                coEvery { tagRepo.add(any(), tag) } returns tag
                coEvery { allocationRepo.add(any(), allocation) } returns allocation

                val uowx = UnitOfWorkExecutor(
                    listOf(),
                    Persisting(
                        transactionManager = WithCtxConnectionTransactionManager(),
                        modelRepos = ModelRepos(),
                        entityRepos = EntityRepos(
                            Tag::class hasEntityRepo tagRepo,
                            RationAllocation::class hasEntityRepo allocationRepo,
                        ),
                        eventRepository = DummyEventRepository(),
                        paramsSerializer = KotlinxParamsSerializer(),
                    ),
                    clock,
                    OpenTelemetry.noop(),
                )

                And("UnitOfWorkExecutor executes Uow with entity changes") {
                    val result = uowx.execute(TestPrincipal, factory) { DummyUow.Params }

                    Then("Result should contain entity changes confirmation") {
                        result shouldBe "Success with entities"
                    }
                }
            }
        }

        And("Ad hoc factory with mixed model and entity changes") {
            val tagToAdd = Tag.environmentTag(departmentId.id, "production")
            val tagToUpdate = Tag.priorityTag(departmentId.id, 5)
            val tagToDelete = Tag.tag(departmentId.id, "deprecated", "true")

            val factory = { exCtx: ExecutionContext ->
                object : ComposableUnitOfWork<TestPrincipal, DummyUow.Params, OwnedDepartment>(exCtx) {
                    override suspend fun tryPerform(
                        principal: TestPrincipal,
                        params: DummyUow.Params,
                    ) = changes {
                        val addedDepartment = add(department)
                        add(tagToAdd)
                        update(tagToUpdate)
                        delete(tagToDelete)
                        addedDepartment
                    }
                }
            }

            When("UnitOfWorkExecutor created with model and entity repos") {
                val departmentRepo = mockk<ModelRepository<DepartmentId, OwnedDepartment>>(relaxed = true)
                val tagRepo = mockk<DeletableEntityRepository<Tag>>(relaxed = true)

                coEvery { departmentRepo.add(any(), department) } returns department
                coEvery { tagRepo.add(any(), tagToAdd) } returns tagToAdd
                coEvery { tagRepo.update(any(), tagToUpdate) } returns tagToUpdate
                coEvery { tagRepo.delete(any(), tagToDelete) } returns true

                val uowx = UnitOfWorkExecutor(
                    listOf(),
                    Persisting(
                        transactionManager = WithCtxConnectionTransactionManager(),
                        modelRepos = ModelRepos(
                            OwnedDepartment::class hasRepo departmentRepo,
                        ),
                        entityRepos = EntityRepos(
                            Tag::class hasEntityRepo tagRepo,
                        ),
                        eventRepository = DummyEventRepository(),
                        paramsSerializer = KotlinxParamsSerializer(),
                    ),
                    clock,
                    OpenTelemetry.noop(),
                )

                And("UnitOfWorkExecutor executes Uow with mixed changes") {
                    val result = uowx.execute(TestPrincipal, factory) { DummyUow.Params }

                    Then("Result should be the added department") {
                        result shouldBe department
                    }
                    And("Model repository was called") {
                        coVerify { departmentRepo.add(any(), department) }
                    }
                    And("Entity repository add was called") {
                        coVerify { tagRepo.add(any(), tagToAdd) }
                    }
                    And("Entity repository update was called") {
                        coVerify { tagRepo.update(any(), tagToUpdate) }
                    }
                    And("Entity repository delete was called") {
                        coVerify { tagRepo.delete(any(), tagToDelete) }
                    }
                }
            }
        }

        And("Ad hoc factory returning a data class result built via roundtrip { p -> }") {
            val persistedDepartment = OwnedDepartment(
                id = departmentId,
                name = "PersistedDepartment",
                headcount = 1,
                ration = Ration.BUBALEH,
                boss = bossId,
                modelState = newState(
                    OwnedDepartmentCreated(
                        departmentId = departmentId,
                        name = "PersistedDepartment",
                        headcount = 1,
                        ration = Ration.BUBALEH,
                        boss = bossId,
                    ),
                ),
            )
            val factory = { exCtx: ExecutionContext ->
                object : ComposableUnitOfWork<TestPrincipal, DummyUow.Params, DeptResult>(exCtx) {
                    override suspend fun tryPerform(
                        principal: TestPrincipal,
                        params: DummyUow.Params,
                    ) = changes {
                        add(department)
                        roundtrip { p -> DeptResult(p(department), "seed") }
                    }
                }
            }

            When("executed top-level with a repo returning a distinct persisted instance") {
                val departmentRepo = mockk<ModelRepository<DepartmentId, OwnedDepartment>>(relaxed = true)
                coEvery { departmentRepo.add(any(), department) } returns persistedDepartment
                val uowx = UnitOfWorkExecutor(
                    listOf(),
                    Persisting(
                        transactionManager = WithCtxConnectionTransactionManager(),
                        modelRepos = ModelRepos(OwnedDepartment::class hasRepo departmentRepo),
                        entityRepos = EntityRepos(),
                        eventRepository = DummyEventRepository(),
                        paramsSerializer = KotlinxParamsSerializer(),
                    ),
                    clock,
                    OpenTelemetry.noop(),
                )

                val result = uowx.execute(TestPrincipal, factory) { DummyUow.Params }

                Then("the transform folds the persisted instance, not the in-memory seed") {
                    result.dept shouldBe persistedDepartment
                    result.dept.name shouldBe "PersistedDepartment"
                    result.note shouldBe "seed"
                }
            }
        }

        And("A composed child UoW registers the model and the result is built via roundtrip { p -> }") {
            val persistedDepartment = OwnedDepartment(
                id = departmentId,
                name = "PersistedDepartment",
                headcount = 1,
                ration = Ration.BUBALEH,
                boss = bossId,
                modelState = newState(
                    OwnedDepartmentCreated(
                        departmentId = departmentId,
                        name = "PersistedDepartment",
                        headcount = 1,
                        ration = Ration.BUBALEH,
                        boss = bossId,
                    ),
                ),
            )
            fun uowxWith(departmentRepo: ModelRepository<DepartmentId, OwnedDepartment>): UnitOfWorkExecutor {
                coEvery { departmentRepo.add(any(), department) } returns persistedDepartment
                return UnitOfWorkExecutor(
                    listOf(),
                    Persisting(
                        transactionManager = WithCtxConnectionTransactionManager(),
                        modelRepos = ModelRepos(OwnedDepartment::class hasRepo departmentRepo),
                        entityRepos = EntityRepos(),
                        eventRepository = DummyEventRepository(),
                        paramsSerializer = KotlinxParamsSerializer(),
                    ),
                    clock,
                    OpenTelemetry.noop(),
                )
            }
            val childRoundtrips = { exCtx: ExecutionContext ->
                object : ComposableUnitOfWork<TestPrincipal, DummyUow.Params, DeptResult>(exCtx) {
                    override suspend fun tryPerform(principal: TestPrincipal, params: DummyUow.Params) = changes {
                        add(department)
                        roundtrip { p -> DeptResult(p(department), "inner") }
                    }
                }
            }

            When("only the INNER (composed) UoW calls roundtrip { p -> }") {
                val outer = { exCtx: ExecutionContext ->
                    object : ComposableUnitOfWork<TestPrincipal, DummyUow.Params, DeptResult>(exCtx) {
                        override suspend fun tryPerform(principal: TestPrincipal, params: DummyUow.Params) = changes {
                            execute(childRoundtrips, principal) { DummyUow.Params }
                        }
                    }
                }
                val repo = mockk<ModelRepository<DepartmentId, OwnedDepartment>>(relaxed = true)
                val result = uowxWith(repo).execute(TestPrincipal, outer) { DummyUow.Params }

                Then("the inner builder is not re-run by the executor; the caller gets the in-memory seed") {
                    result.dept.name shouldBe "KazahDepartment"
                    result.note shouldBe "inner"
                }
            }

            When("BOTH the inner and the outer UoW call roundtrip { p -> }") {
                val outer = { exCtx: ExecutionContext ->
                    object : ComposableUnitOfWork<TestPrincipal, DummyUow.Params, DeptResult>(exCtx) {
                        override suspend fun tryPerform(principal: TestPrincipal, params: DummyUow.Params) = changes {
                            val child = execute(childRoundtrips, principal) { DummyUow.Params }
                            roundtrip { p -> DeptResult(p(child.dept), "outer") }
                        }
                    }
                }
                val repo = mockk<ModelRepository<DepartmentId, OwnedDepartment>>(relaxed = true)
                val result = uowxWith(repo).execute(TestPrincipal, outer) { DummyUow.Params }

                Then("the outer builder wins and resolves persisted; the inner builder does not interfere") {
                    result.dept shouldBe persistedDepartment
                    result.dept.name shouldBe "PersistedDepartment"
                    result.note shouldBe "outer"
                }
            }
        }

        And("Two ClassToUow with the same key") {
            val factories = listOf(
                CreateDepartmentUow::class withFactory { mockk() },
                CreateDepartmentUow::class withFactory { mockk() },
            )

            When("Principal creates UnitOfWorkExecutor") {
                val attempt = {
                    UnitOfWorkExecutor(factories, mockk(), clock, OpenTelemetry.noop())
                }

                Then("Exception is thrown") {
                    val ex = shouldThrow<IllegalArgumentException> { attempt() }
                    ex.message shouldBe "Attempted to register multiple factories for CreateDepartmentUow"
                }
            }
        }

        And("UnitOfWorkExecutor and UnitOfWork are configured") {
            // these doubles hand a result back with an empty change list, so the model has to be
            // persisted: the executor refuses an unregistered new or dirty model in a result
            val department = OwnedDepartment(
                id = departmentId,
                name = "KazahDepartment",
                headcount = 1,
                ration = Ration.BUBALEH,
                boss = bossId,
                modelState = persistentState(V1, null),
            )
            val anotherId = randomDepartmentId()
            val anotherModel = OwnedDepartment(
                id = anotherId,
                name = "LondonDepartment",
                headcount = 1,
                ration = Ration.BUBALEH,
                boss = bossId,
                modelState = newState(
                    OwnedDepartmentCreated(
                        departmentId = anotherId,
                        name = "LondonDepartment",
                        headcount = 1,
                        ration = Ration.BUBALEH,
                        boss = bossId,
                    ),
                ),
            )
            val unitOfWork = mockk<CreateDepartmentUow>()
            val rawUnitOfWork = unitOfWork as UnitOfWork<TestPrincipal, Params, OwnedDepartment>
            val persisting = mockk<Persisting>(relaxed = true)

            every { unitOfWork.name() } returns "MockOfCreateDepartmentUow"
            every { rawUnitOfWork.configuration().persistOrder } returns PersistOrder.Registration
            every { rawUnitOfWork.configuration().writeTxScope } returns WriteTxScope.FLUSH

            val uowx = UnitOfWorkExecutor(
                persisting = persisting,
                factories = listOf(
                    CreateDepartmentUow::class withFactory { unitOfWork },
                ),
                clock = clock,
                openTelemetry = OpenTelemetry.noop(),
            )

            And("UnitOfWork has one retry and returns result") {
                coEvery {
                    persisting.persist(
                        uowName = "MockOfCreateDepartmentUow",
                        params = params,
                        principal = TestPrincipal,
                        modelChanges = listOf(),
                        entityChanges = listOf(),
                        now = clock.instant(),
                        persistOrder = PersistOrder.Registration,
                        connectionMode = REQUIRE_NEW,
                    )
                } returns Pair(uowEvent(), listOf(anotherModel, department))
                every { rawUnitOfWork.configuration() } returns
                    Configuration(StaleRecordFixedRetry(1, ofMillis(100)), PersistOrder.Registration)
                val changes = AccumulatedChanges(department, null, ChangesAccumulator(), PersistOrder.Registration)
                coEvery {
                    rawUnitOfWork.tryPerform(TestPrincipal, eq(params))
                } returns changes

                When("Principal executes UnitOfWork") {
                    val createdDepartment = uowx.execute(CreateDepartmentUow::class, TestPrincipal) { params }

                    Then("Correct result will be returned") {
                        createdDepartment shouldBe department
                    }

                    And("Changes are persisted") {
                        coVerify {
                            persisting.persist(
                                uowName = "MockOfCreateDepartmentUow",
                                params = params,
                                principal = TestPrincipal,
                                modelChanges = changes.modelChangesToPersist,
                                entityChanges = changes.entityChangesToPersist,
                                now = clock.instant(),
                                persistOrder = PersistOrder.Registration,
                                connectionMode = REQUIRE_NEW,
                            )
                        }
                    }
                }
            }

            And("UnitOfWork's changes carry a custom order its configuration does not name") {
                val carried = PersistOrder.Custom { _, _ -> 0 }
                every { rawUnitOfWork.configuration() } returns Configuration.default()
                val changes = AccumulatedChanges(department, null, ChangesAccumulator(), carried)
                coEvery { rawUnitOfWork.tryPerform(TestPrincipal, eq(params)) } returns changes
                coEvery {
                    persisting.persist(
                        uowName = "MockOfCreateDepartmentUow",
                        params = params,
                        principal = TestPrincipal,
                        modelChanges = listOf(),
                        entityChanges = listOf(),
                        now = clock.instant(),
                        persistOrder = carried,
                        connectionMode = REQUIRE_NEW,
                    )
                } returns Pair(uowEvent(), listOf(department))

                When("Principal executes UnitOfWork") {
                    uowx.execute(CreateDepartmentUow::class, TestPrincipal) { params }

                    Then("The changes' order reaches persist, not the configured one") {
                        coVerify {
                            persisting.persist(
                                uowName = "MockOfCreateDepartmentUow",
                                params = params,
                                principal = TestPrincipal,
                                modelChanges = listOf(),
                                entityChanges = listOf(),
                                now = clock.instant(),
                                persistOrder = carried,
                                connectionMode = REQUIRE_NEW,
                            )
                        }
                    }
                }
            }

            And("UnitOfWork throws some user exception") {
                coEvery {
                    rawUnitOfWork.tryPerform(TestPrincipal, eq(params))
                } throws IllegalStateException("User exception")

                When("Principal executes UnitOfWork") {
                    val attempt = suspend {
                        uowx.execute(CreateDepartmentUow::class, TestPrincipal) { params }
                    }

                    Then("Exception is returned") {
                        val ex = shouldThrow<IllegalStateException> { attempt() }
                        ex.message shouldBe "User exception"
                    }

                    And("No changes are persisted") {
                        verify { persisting wasNot Called }
                    }
                }
            }

            And("UnitOfWork has one retry and persisting saves result on second attempt") {
                val retry = mockk<StaleRecordFixedRetry>()
                val ex = StaleRecordException(depId, "department")
                every { rawUnitOfWork.configuration() } returns Configuration(retry, PersistOrder.Registration)
                every { retry.getNextDelay(eq(0), eq(ex)) } returns ofMillis(0)
                coEvery {
                    rawUnitOfWork.tryPerform(TestPrincipal, eq(params))
                } returns AccumulatedChanges(department, null, ChangesAccumulator(), PersistOrder.Registration)
                coEvery {
                    persisting.persist(
                        uowName = "MockOfCreateDepartmentUow",
                        params = params,
                        principal = TestPrincipal,
                        modelChanges = listOf(),
                        entityChanges = listOf(),
                        now = clock.instant(),
                        persistOrder = PersistOrder.Registration,
                        connectionMode = REQUIRE_NEW,
                    )
                } throws ex andThen Pair(uowEvent(), listOf(department))
                coEvery { rawUnitOfWork.onFailure(eq(params), eq(ex)) } throws ex

                When("Principal executes UnitOfWork") {
                    val createdDepartment = uowx.execute(CreateDepartmentUow::class, TestPrincipal) { params }

                    Then("Correct result will be returned") {
                        createdDepartment shouldBe department
                        coVerify(exactly = 1) { retry.getNextDelay(eq(0), eq(ex)) }
                    }
                }
            }

            And("UnitOfWork has one retry and returns onFailure result on second attempt") {
                val retry = mockk<StaleRecordFixedRetry>()
                val ex = StaleRecordException(depId, "department")
                every { rawUnitOfWork.configuration() } returns Configuration(retry, PersistOrder.Registration)
                every { retry.getNextDelay(eq(0), eq(ex)) } returns ofMillis(0)
                every { retry.getNextDelay(eq(1), eq(ex)) } returns null
                coEvery {
                    rawUnitOfWork.tryPerform(TestPrincipal, eq(params))
                } returns AccumulatedChanges(department, null, ChangesAccumulator(), PersistOrder.Registration)
                coEvery {
                    persisting.persist(
                        "MockOfCreateDepartmentUow",
                        eq(params),
                        TestPrincipal,
                        listOf(),
                        listOf(),
                        ofEpochMilli(0),
                        PersistOrder.Registration,
                        REQUIRE_NEW,
                    )
                } throws ex andThenThrows ex
                coEvery { rawUnitOfWork.onFailure(eq(params), eq(ex)) } returns department

                When("Principal executes UnitOfWork") {
                    val createdDepartment = uowx.execute(CreateDepartmentUow::class, TestPrincipal) { params }

                    Then("Correct result will be returned") {
                        createdDepartment shouldBe department
                        coVerify(exactly = 1) { retry.getNextDelay(0, ex) }
                        coVerify(exactly = 1) { retry.getNextDelay(1, ex) }
                    }
                }
            }

            And("UnitOfWork has one retry and Persisting throws StaleRecordException constantly") {
                val ex = StaleRecordException(depId, "department")
                every { rawUnitOfWork.configuration() } returns Configuration.default()
                coEvery {
                    rawUnitOfWork.tryPerform(TestPrincipal, eq(params))
                } returns AccumulatedChanges(department, null, ChangesAccumulator(), PersistOrder.Registration)
                coEvery {
                    persisting.persist(
                        "MockOfCreateDepartmentUow",
                        eq(params),
                        TestPrincipal,
                        listOf(),
                        listOf(),
                        ofEpochMilli(0),
                        PersistOrder.Registration,
                        REQUIRE_NEW,
                    )
                } throws ex
                coEvery { rawUnitOfWork.onFailure(eq(params), eq(ex)) } throws StaleRecordException(depId, "department")

                When("Principal executes UnitOfWork") {
                    val execution = suspend {
                        uowx.execute(CreateDepartmentUow::class, TestPrincipal) { params }
                    }

                    Then("Exception will be thrown") {
                        shouldThrow<StaleRecordException> { execution() }
                    }
                }
            }

            And(
                "UnitOfWork has one retry, has custom exception mapping " +
                    "and Persisting throws StaleRecordException constantly",
            ) {
                val ex = StaleRecordException(depId, "department")
                every { rawUnitOfWork.configuration() } returns Configuration.default()
                coEvery {
                    rawUnitOfWork.tryPerform(TestPrincipal, eq(params))
                } returns AccumulatedChanges(department, null, ChangesAccumulator(), PersistOrder.Registration)
                coEvery {
                    persisting.persist(
                        "MockOfCreateDepartmentUow",
                        eq(params),
                        TestPrincipal,
                        listOf(),
                        listOf(),
                        ofEpochMilli(0),
                        PersistOrder.Registration,
                        REQUIRE_NEW,
                    )
                } throws ex
                coEvery {
                    rawUnitOfWork.onFailure(eq(params), eq(ex))
                } throws IllegalStateException("${depId.id} priunil")

                When("Principal executes UnitOfWork") {
                    val execution = suspend {
                        uowx.execute(CreateDepartmentUow::class, TestPrincipal) { params }
                    }

                    Then("Exception will be thrown") {
                        val isex = shouldThrow<IllegalStateException> { execution() }
                        isex.message shouldBe "${depId.id} priunil"
                    }
                }
            }

            And("Persisting throws UniqueModelRecordViolationException constantly") {
                val ex = UniqueModelRecordViolationException(depId, "DEPARTMENTS", "легендарный_певец_Бока_idx")
                every { rawUnitOfWork.configuration() } returns Configuration.default()
                coEvery {
                    rawUnitOfWork.tryPerform(TestPrincipal, eq(params))
                } returns AccumulatedChanges(department, null, ChangesAccumulator(), PersistOrder.Registration)
                coEvery {
                    persisting.persist(
                        "MockOfCreateDepartmentUow",
                        eq(params),
                        TestPrincipal,
                        listOf(),
                        listOf(),
                        ofEpochMilli(0),
                        PersistOrder.Registration,
                        REQUIRE_NEW,
                    )
                } throws ex
                coEvery { rawUnitOfWork.onFailure(eq(params), eq(ex)) } throws ex

                When("Principal executes UnitOfWork") {
                    val execution = suspend {
                        uowx.execute(CreateDepartmentUow::class, TestPrincipal) { params }
                    }

                    Then("Exception will be thrown") {
                        shouldThrow<UniqueModelRecordViolationException> { execution() }
                    }
                }
            }

            And("Persisting throws ModelRecordConstraintViolationException constantly") {
                val ex = ModelRecordConstraintViolationException(depId, "DEPARTMENTS", "популярный_певец_Жока_idx")
                every { rawUnitOfWork.configuration() } returns Configuration.default()
                coEvery {
                    rawUnitOfWork.tryPerform(TestPrincipal, eq(params))
                } returns AccumulatedChanges(department, null, ChangesAccumulator(), PersistOrder.Registration)
                coEvery {
                    persisting.persist(
                        "MockOfCreateDepartmentUow",
                        eq(params),
                        TestPrincipal,
                        listOf(),
                        listOf(),
                        ofEpochMilli(0),
                        PersistOrder.Registration,
                        REQUIRE_NEW,
                    )
                } throws ex
                coEvery { rawUnitOfWork.onFailure(eq(params), eq(ex)) } throws ex

                When("Principal executes UnitOfWork") {
                    val execution = suspend {
                        uowx.execute(CreateDepartmentUow::class, TestPrincipal) { params }
                    }

                    Then("Exception will be thrown") {
                        shouldThrow<ModelRecordConstraintViolationException> { execution() }
                    }
                }
            }

            And("Persisting throws UniqueModelRecordViolationException and UnitOfWork return result on failure") {
                val resultModel = mockk<OwnedDepartment>()
                val ex = UniqueModelRecordViolationException(depId, "DEPARTMENTS", "легендарный_певец_Бока_idx")
                every { rawUnitOfWork.configuration() } returns Configuration.default()
                coEvery {
                    rawUnitOfWork.tryPerform(TestPrincipal, eq(params))
                } returns AccumulatedChanges(department, null, ChangesAccumulator(), PersistOrder.Registration)
                coEvery {
                    persisting.persist(
                        "MockOfCreateDepartmentUow",
                        eq(params),
                        TestPrincipal,
                        listOf(),
                        listOf(),
                        ofEpochMilli(0),
                        PersistOrder.Registration,
                        REQUIRE_NEW,
                    )
                } throws ex
                coEvery { rawUnitOfWork.onFailure(eq(params), eq(ex)) } returns resultModel

                When("Principal executes UnitOfWork") {
                    val result = uowx.execute(CreateDepartmentUow::class, TestPrincipal) { params }

                    Then("Result is correct") {
                        result shouldBe resultModel
                    }
                }
            }
        }

        And("Persistence exception counter metric") {
            // these doubles hand a result back with an empty change list, so the model has to be
            // persisted: the executor refuses an unregistered new or dirty model in a result
            val department = OwnedDepartment(
                id = departmentId,
                name = "KazahDepartment",
                headcount = 1,
                ration = Ration.BUBALEH,
                boss = bossId,
                modelState = persistentState(V1, null),
            )
            val uowName = "MockOfCreateDepartmentUow"
            val unitOfWork = mockk<CreateDepartmentUow>()
            val rawUnitOfWork = unitOfWork as UnitOfWork<TestPrincipal, Params, OwnedDepartment>
            val persisting = mockk<Persisting>(relaxed = true)
            every { unitOfWork.name() } returns uowName
            every { rawUnitOfWork.configuration() } returns
                Configuration(StaleRecordFixedRetry(1, ofMillis(0)), persistOrder = PersistOrder.Registration)
            coEvery {
                rawUnitOfWork.tryPerform(TestPrincipal, eq(params))
            } returns AccumulatedChanges(department, null, ChangesAccumulator(), PersistOrder.Registration)
            val metricReader = InMemoryMetricReader.create()
            val uowx = UnitOfWorkExecutor(
                persisting = persisting,
                factories = listOf(CreateDepartmentUow::class withFactory { unitOfWork }),
                clock = clock,
                openTelemetry = OpenTelemetryTestConfiguration.create(metricReader = metricReader),
            )

            And("Persisting throws StaleRecordException once then succeeds") {
                val ex = StaleRecordException(depId, "departments")
                coEvery {
                    persisting.persist(
                        uowName = uowName,
                        params = params,
                        principal = TestPrincipal,
                        modelChanges = listOf(),
                        entityChanges = listOf(),
                        now = clock.instant(),
                        persistOrder = PersistOrder.Registration,
                        connectionMode = REQUIRE_NEW,
                    )
                } throws ex andThen Pair(uowEvent(), listOf(department))

                When("Principal executes UnitOfWork") {
                    uowx.execute(CreateDepartmentUow::class, TestPrincipal) { params }

                    Then("Counter records a single retried conflict at attempt 0") {
                        metricReader.persistenceExceptionPoints() shouldBe listOf(
                            ExcPoint(uowName, "StaleRecordException", "departments", 0L, true, 1L),
                        )
                    }

                    Then("Phase timers record each attempt while the uow timer records once") {
                        metricReader.timerCount("uow.perform.timer", uowName) shouldBe 2
                        metricReader.timerCount("uow.persist.timer", uowName) shouldBe 2
                        metricReader.timerCount("uow.timer", uowName) shouldBe 1
                    }

                    Then("Timers use nanosecond bucket boundaries instead of the millisecond-oriented defaults") {
                        listOf("uow.timer", "uow.perform.timer", "uow.persist.timer").forEach { timerName ->
                            metricReader.timerBoundaries(timerName) shouldContain 50_000_000.0
                        }
                    }
                }
            }

            And("Persisting throws StaleRecordException until retries are exhausted") {
                val ex = StaleRecordException(depId, "departments")
                coEvery {
                    persisting.persist(
                        uowName = uowName,
                        params = params,
                        principal = TestPrincipal,
                        modelChanges = listOf(),
                        entityChanges = listOf(),
                        now = clock.instant(),
                        persistOrder = PersistOrder.Registration,
                        connectionMode = REQUIRE_NEW,
                    )
                } throws ex
                coEvery { rawUnitOfWork.onFailure(eq(params), eq(ex)) } returns department

                When("Principal executes UnitOfWork") {
                    uowx.execute(CreateDepartmentUow::class, TestPrincipal) { params }

                    Then("Counter records the retried conflict and the exhausted failure") {
                        metricReader.persistenceExceptionPoints().toSet() shouldBe setOf(
                            ExcPoint(uowName, "StaleRecordException", "departments", 0L, true, 1L),
                            ExcPoint(uowName, "StaleRecordException", "departments", 1L, false, 1L),
                        )
                    }
                }
            }

            And("Persisting succeeds on the first attempt") {
                coEvery {
                    persisting.persist(
                        uowName = uowName,
                        params = params,
                        principal = TestPrincipal,
                        modelChanges = listOf(),
                        entityChanges = listOf(),
                        now = clock.instant(),
                        persistOrder = PersistOrder.Registration,
                        connectionMode = REQUIRE_NEW,
                    )
                } returns Pair(uowEvent(), listOf(department))

                When("Principal executes UnitOfWork") {
                    uowx.execute(CreateDepartmentUow::class, TestPrincipal) { params }

                    Then("Counter is not incremented") {
                        metricReader.persistenceExceptionPoints() shouldBe listOf()
                    }
                }
            }

            And("Persisting throws a non-retryable UniqueModelRecordViolationException") {
                val ex = UniqueModelRecordViolationException(depId, "DEPARTMENTS", "departments_name_idx")
                coEvery {
                    persisting.persist(
                        uowName = uowName,
                        params = params,
                        principal = TestPrincipal,
                        modelChanges = listOf(),
                        entityChanges = listOf(),
                        now = clock.instant(),
                        persistOrder = PersistOrder.Registration,
                        connectionMode = REQUIRE_NEW,
                    )
                } throws ex
                coEvery { rawUnitOfWork.onFailure(eq(params), eq(ex)) } returns department

                When("Principal executes UnitOfWork") {
                    uowx.execute(CreateDepartmentUow::class, TestPrincipal) { params }

                    Then("Counter records the constraint table and a non-retried failure at attempt 0") {
                        metricReader.persistenceExceptionPoints() shouldBe listOf(
                            ExcPoint(uowName, "UniqueModelRecordViolationException", "DEPARTMENTS", 0L, false, 1L),
                        )
                    }
                }
            }

            And("Persisting throws an exception without a table name") {
                val ex = UniqueUowEventRecordViolationException(UUID.randomUUID(), uowName, null, "uow_events_idx")
                coEvery {
                    persisting.persist(
                        uowName = uowName,
                        params = params,
                        principal = TestPrincipal,
                        modelChanges = listOf(),
                        entityChanges = listOf(),
                        now = clock.instant(),
                        persistOrder = PersistOrder.Registration,
                        connectionMode = REQUIRE_NEW,
                    )
                } throws ex
                coEvery { rawUnitOfWork.onFailure(eq(params), eq(ex)) } returns department

                When("Principal executes UnitOfWork") {
                    uowx.execute(CreateDepartmentUow::class, TestPrincipal) { params }

                    Then("Counter falls back to the unknown table") {
                        metricReader.persistenceExceptionPoints() shouldBe listOf(
                            ExcPoint(uowName, "UniqueUowEventRecordViolationException", "unknown", 0L, false, 1L),
                        )
                    }
                }
            }
        }

        And("UnitOfWork with FULL_UOW write tx scope") {
            // these doubles hand a result back with an empty change list, so the model has to be
            // persisted: the executor refuses an unregistered new or dirty model in a result
            val department = OwnedDepartment(
                id = departmentId,
                name = "KazahDepartment",
                headcount = 1,
                ration = Ration.BUBALEH,
                boss = bossId,
                modelState = persistentState(V1, null),
            )
            val uowName = "MockOfCreateDepartmentUow"
            val unitOfWork = mockk<CreateDepartmentUow>()
            val rawUnitOfWork = unitOfWork as UnitOfWork<TestPrincipal, Params, OwnedDepartment>
            val persisting = mockk<Persisting>(relaxed = true)
            every { unitOfWork.name() } returns uowName
            every { rawUnitOfWork.configuration() } returns Configuration(
                retry = StaleRecordFixedRetry(1, ofMillis(0)),
                writeTxScope = WriteTxScope.FULL_UOW,
            )
            coEvery {
                rawUnitOfWork.tryPerform(TestPrincipal, eq(params))
            } returns AccumulatedChanges(department, null, ChangesAccumulator(), PersistOrder.Registration)
            coEvery { persisting.transactionally(any<suspend () -> Any?>()) } coAnswers {
                firstArg<suspend () -> Any?>().invoke()
            }
            val uowx = UnitOfWorkExecutor(
                persisting = persisting,
                factories = listOf(CreateDepartmentUow::class withFactory { unitOfWork }),
                clock = clock,
                openTelemetry = OpenTelemetry.noop(),
            )

            And("Persisting succeeds") {
                coEvery {
                    persisting.persist(
                        uowName = uowName,
                        params = params,
                        principal = TestPrincipal,
                        modelChanges = listOf(),
                        entityChanges = listOf(),
                        now = clock.instant(),
                        persistOrder = PersistOrder.Registration,
                        connectionMode = REQUIRE_EXISTING,
                    )
                } returns Pair(uowEvent(), listOf(department))

                When("Principal executes UnitOfWork") {
                    val result = uowx.execute(CreateDepartmentUow::class, TestPrincipal) { params }

                    Then("Perform and persist run inside one transaction and publish follows the commit") {
                        result shouldBe department
                        coVerifyOrder {
                            persisting.transactionally(any<suspend () -> Any?>())
                            persisting.persist(
                                uowName = uowName,
                                params = params,
                                principal = TestPrincipal,
                                modelChanges = listOf(),
                                entityChanges = listOf(),
                                now = clock.instant(),
                                persistOrder = PersistOrder.Registration,
                                connectionMode = REQUIRE_EXISTING,
                            )
                            persisting.publish(any())
                        }
                    }
                }
            }

            And("Persisting throws StaleRecordException until retries are exhausted") {
                val ex = StaleRecordException(depId, "departments")
                coEvery {
                    persisting.persist(
                        uowName = uowName,
                        params = params,
                        principal = TestPrincipal,
                        modelChanges = listOf(),
                        entityChanges = listOf(),
                        now = clock.instant(),
                        persistOrder = PersistOrder.Registration,
                        connectionMode = REQUIRE_EXISTING,
                    )
                } throws ex
                coEvery { rawUnitOfWork.onFailure(eq(params), eq(ex)) } returns department

                When("Principal executes UnitOfWork") {
                    uowx.execute(CreateDepartmentUow::class, TestPrincipal) { params }

                    Then("A transaction is opened per attempt and nothing is published") {
                        coVerify(exactly = 2) { persisting.transactionally(any<suspend () -> Any?>()) }
                        coVerify(exactly = 0) { persisting.publish(any()) }
                    }
                }
            }
        }
    }

    Given("A composable UnitOfWork registered in the executor") {
        val clock = fixedUTC(ofEpochMilli(0))
        val departmentId = randomDepartmentId()
        val bossId = EmployeeId(UUID.randomUUID())
        val department = OwnedDepartment(
            id = departmentId,
            name = "KazahDepartment",
            headcount = 1,
            ration = Ration.BUBALEH,
            boss = bossId,
            modelState = newState(
                OwnedDepartmentCreated(
                    departmentId = departmentId,
                    name = "KazahDepartment",
                    headcount = 1,
                    ration = Ration.BUBALEH,
                    boss = bossId,
                ),
            ),
        )
        val persisting = mockk<Persisting>(relaxed = true)
        @Suppress("UNCHECKED_CAST")
        val composableClass = ComposableDummyUow::class as KClass<ComposableDummyUow<OwnedDepartment>>
        val uowx = UnitOfWorkExecutor(
            factories = listOf(
                composableClass withFactory {
                    object : ComposableDummyUow<OwnedDepartment>(it) {
                        override suspend fun tryPerform(principal: TestPrincipal, params: Params) = changes {
                            add(department)
                        }
                    }
                },
            ),
            persisting = persisting,
            clock = clock,
            openTelemetry = OpenTelemetry.noop(),
        )
        coEvery {
            persisting.persist(
                uowName = any(),
                params = ComposableDummyUow.Params,
                principal = TestPrincipal,
                modelChanges = any(),
                entityChanges = any(),
                now = any(),
                persistOrder = any(),
                connectionMode = any(),
            )
        } returns Pair(uowEvent(), listOf(department))

        When("Principal executes composable UnitOfWork") {
            val result = uowx.execute(composableClass, TestPrincipal) { ComposableDummyUow.Params }

            Then("The registered model comes back bare as the result") {
                result shouldBe department
            }

            And("Its add went to persisting") {
                coVerify {
                    persisting.persist(
                        uowName = any(),
                        params = ComposableDummyUow.Params,
                        principal = TestPrincipal,
                        modelChanges = match { it.size == 1 && it.single().id == departmentId },
                        entityChanges = listOf(),
                        now = clock.instant(),
                        persistOrder = any(),
                        connectionMode = REQUIRE_NEW,
                    )
                }
            }
        }
    }

    Given("A composable UnitOfWork with a roundtrip result registered in the executor") {
        val clock = fixedUTC(ofEpochMilli(0))
        val departmentId = randomDepartmentId()
        val bossId = EmployeeId(UUID.randomUUID())
        val department = OwnedDepartment(
            id = departmentId,
            name = "KazahDepartment",
            headcount = 1,
            ration = Ration.BUBALEH,
            boss = bossId,
            modelState = newState(
                OwnedDepartmentCreated(
                    departmentId = departmentId,
                    name = "KazahDepartment",
                    headcount = 1,
                    ration = Ration.BUBALEH,
                    boss = bossId,
                ),
            ),
        )
        val flushedDepartment = OwnedDepartment(
            id = departmentId,
            name = "FlushedDepartment",
            headcount = 1,
            ration = Ration.BUBALEH,
            boss = bossId,
            modelState = newState(
                OwnedDepartmentCreated(
                    departmentId = departmentId,
                    name = "FlushedDepartment",
                    headcount = 1,
                    ration = Ration.BUBALEH,
                    boss = bossId,
                ),
            ),
        )
        val persisting = mockk<Persisting>(relaxed = true)
        @Suppress("UNCHECKED_CAST")
        val composableClass = ComposableDummyUow::class as KClass<ComposableDummyUow<WrappedDepartment>>
        val uowx = UnitOfWorkExecutor(
            factories = listOf(
                composableClass withFactory {
                    object : ComposableDummyUow<WrappedDepartment>(it) {
                        override suspend fun tryPerform(principal: TestPrincipal, params: Params) = changes {
                            add(department)
                            roundtrip { p -> WrappedDepartment(p(department), "wrapped") }
                        }
                    }
                },
            ),
            persisting = persisting,
            clock = clock,
            openTelemetry = OpenTelemetry.noop(),
        )
        coEvery {
            persisting.persist(
                uowName = any(),
                params = ComposableDummyUow.Params,
                principal = TestPrincipal,
                modelChanges = any(),
                entityChanges = any(),
                now = any(),
                persistOrder = any(),
                connectionMode = any(),
            )
        } returns Pair(uowEvent(), listOf(flushedDepartment))

        When("Principal executes composable UnitOfWork") {
            val result = uowx.execute(composableClass, TestPrincipal) { ComposableDummyUow.Params }

            Then("The builder is rerun over the flushed set and the result is bare") {
                result shouldBe WrappedDepartment(flushedDepartment, "wrapped")
            }
        }
    }

    Given("A plain UnitOfWork that returns a model it never registered") {
        val clock = fixedUTC(ofEpochMilli(0))
        val persisting = mockk<Persisting>(relaxed = true)
        val fresh = com.razz.eva.domain.TestModel.Factory.createdTestModel("MLG", 420)
        @Suppress("UNCHECKED_CAST")
        val uowClass = DummyUow::class as KClass<DummyUow<com.razz.eva.domain.TestModel.CreatedTestModel>>
        val uowx = UnitOfWorkExecutor(
            factories = listOf(
                uowClass withFactory {
                    object : DummyUow<com.razz.eva.domain.TestModel.CreatedTestModel>(it) {
                        override suspend fun tryPerform(principal: TestPrincipal, params: Params) = changes {
                            add(com.razz.eva.domain.TestModel.Factory.createdTestModel("registered", 1))
                            fresh
                        }
                    }
                },
            ),
            persisting = persisting,
            clock = clock,
            openTelemetry = OpenTelemetry.noop(),
        )

        When("Principal executes it") {
            val attempt = suspend { uowx.execute(uowClass, TestPrincipal) { DummyUow.Params } }

            Then("The executor refuses the unregistered result and nothing is persisted") {
                val ex = shouldThrow<IllegalStateException> { attempt() }
                checkNotNull(ex.message) shouldContainText "the write would be silently dropped"
                verify { persisting wasNot Called }
            }
        }
    }

    Given("A UnitOfWork whose tryPerform returns a stub") {
        val clock = fixedUTC(ofEpochMilli(0))
        val persisting = mockk<Persisting>(relaxed = true)
        @Suppress("UNCHECKED_CAST")
        val uowClass = DummyUow::class as KClass<DummyUow<String>>
        val uowx = UnitOfWorkExecutor(
            factories = listOf(
                uowClass withFactory {
                    object : DummyUow<String>(it) {
                        @OptIn(TestDoubleApi::class)
                        override suspend fun tryPerform(principal: TestPrincipal, params: Params) =
                            stubChanges("NOT A REAL OUTCOME")
                    }
                },
            ),
            persisting = persisting,
            clock = clock,
            openTelemetry = OpenTelemetry.noop(),
        )

        When("Principal executes it") {
            val attempt = suspend {
                uowx.execute(uowClass, TestPrincipal) { DummyUow.Params }
            }

            Then("The executor refuses the stub and nothing is persisted") {
                val ex = shouldThrow<IllegalStateException> { attempt() }
                checkNotNull(ex.message) shouldContainText "test doubles"
                verify { persisting wasNot Called }
            }
        }
    }
})

private data class WrappedDepartment(val department: OwnedDepartment, val label: String)

private fun uowEvent() = UowEvent(
    id = UowEvent.Id.random(),
    uowName = UowEvent.UowName("MockOfCreateDepartmentUow"),
    principal = TestPrincipal,
    modelEvents = listOf(),
    idempotencyKey = null,
    params = "{}",
    occurredAt = ofEpochMilli(0),
)

private data class ExcPoint(
    val uowName: String?,
    val exception: String?,
    val table: String?,
    val attempt: Long?,
    val willRetry: Boolean?,
    val value: Long,
)

private fun InMemoryMetricReader.acquisitionsSum(): Long =
    collectAllMetrics()
        .filter { it.name == "uow.perform.connection.acquisitions" }
        .flatMap { metric -> metric.histogramData.points }
        .sumOf { it.sum }
        .toLong()

private fun InMemoryMetricReader.timerBoundaries(timerName: String): List<Double> =
    collectAllMetrics()
        .filter { it.name == timerName }
        .flatMap { metric -> metric.histogramData.points }
        .firstOrNull()?.boundaries ?: listOf()

private fun InMemoryMetricReader.timerCount(timerName: String, uowName: String): Long =
    collectAllMetrics()
        .filter { it.name == timerName }
        .flatMap { metric -> metric.histogramData.points }
        .filter { it.attributes.get(AttributeKey.stringKey("uow.name")) == uowName }
        .sumOf { it.count }

private fun InMemoryMetricReader.persistenceExceptionPoints(): List<ExcPoint> =
    collectAllMetrics()
        .filter { it.name == "uow.persistence_exception" }
        .flatMap { metric -> metric.longSumData.points }
        .map { point ->
            ExcPoint(
                uowName = point.attributes.get(AttributeKey.stringKey("uow.name")),
                exception = point.attributes.get(AttributeKey.stringKey("exception")),
                table = point.attributes.get(AttributeKey.stringKey("table")),
                attempt = point.attributes.get(AttributeKey.longKey("attempt")),
                willRetry = point.attributes.get(AttributeKey.booleanKey("will_retry")),
                value = point.value,
            )
        }

private data class DeptResult(val dept: OwnedDepartment, val note: String)
