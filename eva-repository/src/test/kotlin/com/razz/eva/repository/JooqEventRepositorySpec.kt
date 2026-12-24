package com.razz.eva.repository

import com.razz.eva.IdempotencyKey
import com.razz.eva.domain.DepartmentEvent.OrphanedDepartmentCreated
import com.razz.eva.domain.DepartmentId.Companion.randomDepartmentId
import com.razz.eva.domain.EmployeeEvent.EmailChanged
import com.razz.eva.domain.EmployeeEvent.EmployeeCreated
import com.razz.eva.domain.EmployeeId
import com.razz.eva.domain.EmployeeId.Companion.randomEmployeeId
import com.razz.eva.domain.ModelWithPrincipalEvent
import com.razz.eva.domain.Name
import com.razz.eva.domain.Pin
import com.razz.eva.domain.Principal
import com.razz.eva.domain.Principal.Id
import com.razz.eva.domain.Ration
import com.razz.eva.domain.VersionedEvent
import com.razz.eva.domain.Wire
import com.razz.eva.events.EventFormat
import com.razz.eva.events.UowEvent
import com.razz.eva.events.UowEvent.ModelEventId
import com.razz.eva.events.UowEvent.UowName
import com.razz.eva.events.db.tables.ModelEvents.MODEL_EVENTS
import com.razz.eva.events.db.tables.UowEvents.UOW_EVENTS
import com.razz.eva.events.db.tables.records.ModelEventsRecord
import com.razz.eva.events.db.tables.records.UowEventsRecord
import com.razz.eva.persistence.PersistenceException
import com.razz.eva.persistence.executor.FakeMemorizingQueryExecutor
import com.razz.eva.persistence.executor.FakeMemorizingQueryExecutor.ExecutionStep.QueryExecuted
import com.razz.eva.serialization.json.JsonFormat.json
import com.razz.eva.test.tracing.OpenTelemetryTestConfiguration
import com.razz.eva.tracing.use
import com.razz.eva.uow.params.kotlinx.UowParams
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.opentelemetry.context.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json.Default.parseToJsonElement
import org.jooq.SQLDialect.POSTGRES
import org.jooq.impl.DSL
import java.time.Instant.now
import java.util.UUID.randomUUID

@Serializable
data class Params(
    val id: Int,
    val name: String,
    override val idempotencyKey: IdempotencyKey,
) : UowParams<Params> {
    override fun serialization() = serializer()
}

@Wire("Employee", Pin("b9b02d66"))
data class Praised(
    override val modelId: EmployeeId,
    val words: String,
) : VersionedEvent<EmployeeId>, ModelWithPrincipalEvent<EmployeeId> {
    override val modelName: String get() = "Employee"
}

class JooqEventRepositorySpec : BehaviorSpec({
    val now = now()

    val openTelemetry = OpenTelemetryTestConfiguration.create()

    val anotherPrincipal = object : Principal<String> {
        override val id = Id("ANOTHER_ID")
        override val name = Principal.Name("ANOTHER_PRINCIPAL")
    }

    Given("SqlEventRepository with hacked queryExecutor and tracing context") {
        val dslContext = DSL.using(POSTGRES)
        val queryExecutor = FakeMemorizingQueryExecutor()
        val eventRepo = JooqEventRepository(queryExecutor, dslContext, openTelemetry)

        And("Unit of Work Event") {
            val depId = randomDepartmentId()
            val empId = randomEmployeeId()
            val params = Params(1, "Nik", IdempotencyKey.random())
            val uowEvent = UowEvent(
                id = UowEvent.Id.random(),
                uowName = UowName("TestUow"),
                principal = TestPrincipal,
                modelEvents = listOf(
                    ModelEventId.random() to OrphanedDepartmentCreated(
                        depId,
                        "PoContrE",
                        1_337,
                        Ration.SHAKSHOUKA,
                    ),
                    ModelEventId.random() to EmployeeCreated(
                        empId,
                        Name("rabotyaga", "#1"),
                        depId,
                        "rabotyaga1@top_pocontre.eu",
                        Ration.SHAKSHOUKA,
                    ),
                    ModelEventId.random() to EmailChanged(
                        empId,
                        "old@email.com",
                        "new@email.com",
                        anotherPrincipal,
                    ),
                ),
                idempotencyKey = params.idempotencyKey,
                params = json.encodeToString(params.serialization(), params),
                occurredAt = now,
            )

            When("Principal saving Unit of Work Event with two model events") {
                val span = openTelemetry.tracerProvider.get("JooqEventRepositorySpec")
                    .spanBuilder("Test").setParent(Context.root()).startSpan()

                val spanId = span.spanContext.spanId
                val traceId = span.spanContext.traceId
                val traceFlags = span.spanContext.traceFlags.asHex()

                span.use {
                    eventRepo.add(uowEvent)
                }

                Then("Query executor should receive one uow event and two model events") {
                    queryExecutor.executionHistory shouldBe listOf(
                        QueryExecuted(
                            dslContext,
                            dslContext.insertQuery(UOW_EVENTS)
                                .also {
                                    it.setRecord(
                                        UowEventsRecord().apply {
                                            this.id = uowEvent.id.uuidValue()
                                            this.name = uowEvent.uowName.toString()
                                            this.idempotencyKey = uowEvent.idempotencyKey?.stringValue()
                                            this.principalName = "TEST_PRINCIPAL"
                                            this.principalId = "THIS_IS_SINGLETON"
                                            this.occurredAt = now
                                            this.modelEvents = uowEvent
                                                .modelEvents.map { (id, _) -> id.uuidValue() }.toTypedArray()
                                            this.params = parseToJsonElement(
                                                """
                                                {
                                                    "id":1,
                                                    "name":"Nik",
                                                    "idempotencyKey":"${uowEvent.idempotencyKey?.stringValue()}"
                                                }
                                                """,
                                            ).toString()
                                        },
                                    )
                                },
                        ),
                        QueryExecuted(
                            dslContext,
                            dslContext.insertQuery(MODEL_EVENTS)
                                .also {
                                    it.addRecord(
                                        uowEvent.modelEvents[0].let { (key, value) ->
                                            ModelEventsRecord().apply {
                                                this.id = key.uuidValue()
                                                this.uowId = uowEvent.id.uuidValue()
                                                this.modelId = value.modelId.id.toString()
                                                this.name = value.eventName()
                                                this.modelName = value.modelName
                                                this.occurredAt = now
                                                this.payload = json.parseToJsonElement("""
                                                        {
                                                            "principalId":"THIS_IS_SINGLETON",
                                                            "principalName":"TEST_PRINCIPAL",
                                                            "principalContext": {
                                                              "AGENT":"Mozilla/5.0 (X11; Linux x86_64)"
                                                            },
                                                            "name":"PoContrE",
                                                            "headcount":1337,
                                                            "ration":"SHAKSHOUKA"
                                                        }
                                                    """).toString()
                                                this.tracingContext = """
                                                    {"traceparent":"00-$traceId-$spanId-$traceFlags"}
                                                """.trimIndent()
                                            }
                                        },
                                    )
                                    it.addRecord(
                                        uowEvent.modelEvents[1].let { (key, value) ->
                                            ModelEventsRecord().apply {
                                                this.id = key.uuidValue()
                                                this.uowId = uowEvent.id.uuidValue()
                                                this.modelId = value.modelId.id.toString()
                                                this.name = value.eventName()
                                                this.modelName = value.modelName
                                                this.occurredAt = now
                                                this.payload = json.parseToJsonElement("""
                                                        {
                                                            "employeeId":"${empId.id}",
                                                            "name":{"first":"rabotyaga","last":"#1"},
                                                            "departmentId":"${depId.id}",
                                                            "email":"rabotyaga1@top_pocontre.eu",
                                                            "ration":"SHAKSHOUKA"
                                                        }
                                                    """).toString()
                                                this.tracingContext = """
                                                    {"traceparent":"00-$traceId-$spanId-$traceFlags"}
                                                """.trimIndent()
                                            }
                                        },
                                    )
                                    it.addRecord(
                                        uowEvent.modelEvents[2].let { (key, value) ->
                                            ModelEventsRecord().apply {
                                                this.id = key.uuidValue()
                                                this.uowId = uowEvent.id.uuidValue()
                                                this.modelId = value.modelId.id.toString()
                                                this.name = value.eventName()
                                                this.modelName = value.modelName
                                                this.occurredAt = now
                                                this.payload = json.parseToJsonElement("""
                                                        {
                                                            "principalId":"ANOTHER_ID",
                                                            "principalName":"TEST_PRINCIPAL",
                                                            "principalContext": {
                                                              "AGENT":"Mozilla/5.0 (X11; Linux x86_64)"
                                                            },
                                                            "oldEmail":"old@email.com",
                                                            "newEmail":"new@email.com"
                                                        }
                                                    """).toString()
                                                this.tracingContext = """
                                                    {"traceparent":"00-$traceId-$spanId-$traceFlags"}
                                                """.trimIndent()
                                            }
                                        },
                                    )
                                },
                        ),
                    )
                }
            }
        }
    }

    Given("Another sqlEventRepository with hacked queryExecutor and tracing context") {
        val dslContext = DSL.using(POSTGRES)
        val queryExecutor = FakeMemorizingQueryExecutor()

        val eventRepo = JooqEventRepository(queryExecutor, dslContext)

        And("Unit of Work Event without model events") {
            val params = Params(1, "Nik", IdempotencyKey.random())
            val uowEvent = UowEvent(
                id = UowEvent.Id(randomUUID()),
                uowName = UowName("TestUow"),
                principal = TestPrincipal,
                modelEvents = listOf(),
                idempotencyKey = params.idempotencyKey,
                params = json.encodeToString(params.serialization(), params),
                occurredAt = now,
            )

            When("Principal saving Unit of Work Event") {
                eventRepo.add(uowEvent)

                Then("Query executor should receive one uow event") {
                    queryExecutor.executionHistory shouldBe listOf(
                        QueryExecuted(
                            dslContext,
                            dslContext.insertQuery(UOW_EVENTS)
                                .also {
                                    it.setRecord(
                                        UowEventsRecord().apply {
                                            this.id = uowEvent.id.uuidValue()
                                            this.name = uowEvent.uowName.toString()
                                            this.idempotencyKey = uowEvent.idempotencyKey?.stringValue()
                                            this.principalName = "TEST_PRINCIPAL"
                                            this.principalId = "THIS_IS_SINGLETON"
                                            this.occurredAt = now
                                            this.modelEvents = uowEvent
                                                .modelEvents.map { (id, _) -> id.uuidValue() }.toTypedArray()
                                            this.params = parseToJsonElement(
                                                """
                                                {
                                                    "id":1,
                                                    "name":"Nik",
                                                    "idempotencyKey":"${uowEvent.idempotencyKey?.stringValue()}"
                                                }
                                                """,
                                            ).toString()
                                        },
                                    )
                                },
                        ),
                    )
                }
            }
        }
    }

    Given("Another sqlEventRepository with hacked queryExecutor and no tracing context") {
        val dslContext = DSL.using(POSTGRES)
        val queryExecutor = FakeMemorizingQueryExecutor()

        val eventRepo = JooqEventRepository(queryExecutor, dslContext)

        And("Unit of Work Event without model events") {
            val params = Params(1, "Nik", IdempotencyKey.random())
            val uowEvent = UowEvent(
                id = UowEvent.Id(randomUUID()),
                uowName = UowName("TestUow"),
                principal = TestPrincipal,
                modelEvents = listOf(),
                idempotencyKey = params.idempotencyKey,
                params = json.encodeToString(params.serialization(), params),
                occurredAt = now,
            )

            When("Principal saving Unit of Work Event") {
                eventRepo.add(uowEvent)

                Then("Query executor should receive one uow event") {
                    queryExecutor.executionHistory shouldBe listOf(
                        QueryExecuted(
                            dslContext,
                            dslContext.insertQuery(UOW_EVENTS)
                                .also {
                                    it.setRecord(
                                        UowEventsRecord().apply {
                                            id = uowEvent.id.uuidValue()
                                            name = uowEvent.uowName.toString()
                                            idempotencyKey = uowEvent.idempotencyKey?.stringValue()
                                            principalName = "TEST_PRINCIPAL"
                                            principalId = "THIS_IS_SINGLETON"
                                            occurredAt = now
                                            modelEvents = uowEvent
                                                .modelEvents.map { (id, _) -> id.uuidValue() }.toTypedArray()
                                            this.params = parseToJsonElement(
                                                """
                                                {
                                                    "id":1,
                                                    "name":"Nik",
                                                    "idempotencyKey":"${uowEvent.idempotencyKey?.stringValue()}"
                                                }
                                                """,
                                            ).toString()
                                        },
                                    )
                                },
                        ),
                    )
                }
            }
        }
    }

    Given("a unit of work with a versioned event") {
        val dslContext = DSL.using(POSTGRES)
        val queryExecutor = FakeMemorizingQueryExecutor()
        val praised = Praised(randomEmployeeId(), "well done")
        val eventId = ModelEventId.random()
        val uowEvent = UowEvent(
            id = UowEvent.Id.random(),
            uowName = UowName("TestUow"),
            principal = TestPrincipal,
            modelEvents = listOf(eventId to praised),
            idempotencyKey = null,
            params = "{}",
            occurredAt = now,
            eventFormat = EventFormat(json.serializersModule),
        )

        When("it is saved") {
            JooqEventRepository(queryExecutor, dslContext).add(uowEvent)

            Then("the row has all its properties, the principal and the version") {
                queryExecutor.executionHistory.last() shouldBe QueryExecuted(
                    dslContext,
                    dslContext.insertQuery(MODEL_EVENTS).also {
                        it.addRecord(
                            ModelEventsRecord().apply {
                                this.id = eventId.uuidValue()
                                this.uowId = uowEvent.id.uuidValue()
                                this.modelId = praised.modelId.stringValue()
                                this.name = "Praised"
                                this.modelName = "Employee"
                                this.occurredAt = now
                                this.payload =
                                    """{"principalId":"THIS_IS_SINGLETON","principalName":"TEST_PRINCIPAL",""" +
                                    """"principalContext":{"AGENT":"Mozilla/5.0 (X11; Linux x86_64)"},""" +
                                    """"modelId":{"id":"${praised.modelId.id}"},"words":"well done"}"""
                                this.eventVersion = "1 b9b02d66"
                            },
                        )
                    },
                )
            }
        }
    }

    Given("an sqlEventRepository with maxEventPayloadSize set to 100 bytes") {
        val dslContext = DSL.using(POSTGRES)
        val queryExecutor = FakeMemorizingQueryExecutor()
        val eventRepo = JooqEventRepository(queryExecutor, dslContext, maxEventPayloadSize = 100)

        When("trying to insert an event with a payload size exceeding the maxEventPayloadSize") {
            val params = Params(1, "Nik", IdempotencyKey.random())
            val eventId = UowEvent.Id(randomUUID())
            val departmentId = randomDepartmentId()
            val modelEventId = ModelEventId.random()
            val uowEvent = UowEvent(
                id = eventId,
                uowName = UowName("TestUow"),
                principal = TestPrincipal,
                modelEvents = listOf(
                    modelEventId to OrphanedDepartmentCreated(
                        departmentId,
                        "Engineering".repeat(100),
                        1_333,
                        Ration.SHAKSHOUKA,
                    ),
                ),
                idempotencyKey = params.idempotencyKey,
                params = json.encodeToString(params.serialization(), params),
                occurredAt = now,
            )

            val exception = shouldThrow<PersistenceException.EventPayloadTooLargeException> {
                eventRepo.add(uowEvent)
            }

            Then("it should reject the event and throw an EventPayloadTooLargeException") {
                exception.eventId shouldBe eventId.uuidValue()
                exception.modelEventId shouldBe modelEventId.uuidValue()
                exception.payloadSize shouldBe 1280
                exception.maxEventPayloadSize shouldBe 100
            }
        }
    }

    Given("an sqlEventRepository with maxParamsSize set to 64 bytes") {
        val dslContext = DSL.using(POSTGRES)
        val queryExecutor = FakeMemorizingQueryExecutor()
        val eventRepo = JooqEventRepository(queryExecutor, dslContext, maxParamsSize = 64)

        When("inserting an uow event with params exceeding the maxParamsSize") {
            val params = Params(1, "Nik".repeat(100), IdempotencyKey.random())
            val serializedParams = json.encodeToString(params.serialization(), params)
            val uowEvent = UowEvent(
                id = UowEvent.Id(randomUUID()),
                uowName = UowName("TestUow"),
                principal = TestPrincipal,
                modelEvents = listOf(),
                idempotencyKey = params.idempotencyKey,
                params = serializedParams,
                occurredAt = now,
            )
            eventRepo.add(uowEvent)

            Then("it should store a self-describing marker instead of the oversized params") {
                val paramsSize = serializedParams.toByteArray(Charsets.UTF_8).size
                queryExecutor.executionHistory shouldBe listOf(
                    QueryExecuted(
                        dslContext,
                        dslContext.insertQuery(UOW_EVENTS)
                            .also {
                                it.setRecord(
                                    UowEventsRecord().apply {
                                        this.id = uowEvent.id.uuidValue()
                                        this.name = uowEvent.uowName.toString()
                                        this.idempotencyKey = uowEvent.idempotencyKey?.stringValue()
                                        this.principalName = "TEST_PRINCIPAL"
                                        this.principalId = "THIS_IS_SINGLETON"
                                        this.occurredAt = now
                                        this.modelEvents = arrayOf()
                                        this.params = """{"_params_elided":{"bytes":$paramsSize,"max":64}}"""
                                    },
                                )
                            },
                    ),
                )
            }
        }

        When("inserting an uow event with params within the maxParamsSize") {
            val queryExecutorUnderLimit = FakeMemorizingQueryExecutor()
            val eventRepoUnderLimit = JooqEventRepository(queryExecutorUnderLimit, dslContext, maxParamsSize = 1024)
            val params = Params(1, "Nik", IdempotencyKey.random())
            val serializedParams = json.encodeToString(params.serialization(), params)
            val uowEvent = UowEvent(
                id = UowEvent.Id(randomUUID()),
                uowName = UowName("TestUow"),
                principal = TestPrincipal,
                modelEvents = listOf(),
                idempotencyKey = params.idempotencyKey,
                params = serializedParams,
                occurredAt = now,
            )
            eventRepoUnderLimit.add(uowEvent)

            Then("it should store the params verbatim") {
                queryExecutorUnderLimit.executionHistory shouldBe listOf(
                    QueryExecuted(
                        dslContext,
                        dslContext.insertQuery(UOW_EVENTS)
                            .also {
                                it.setRecord(
                                    UowEventsRecord().apply {
                                        this.id = uowEvent.id.uuidValue()
                                        this.name = uowEvent.uowName.toString()
                                        this.idempotencyKey = uowEvent.idempotencyKey?.stringValue()
                                        this.principalName = "TEST_PRINCIPAL"
                                        this.principalId = "THIS_IS_SINGLETON"
                                        this.occurredAt = now
                                        this.modelEvents = arrayOf()
                                        this.params = serializedParams
                                    },
                                )
                            },
                    ),
                )
            }
        }
    }
})
