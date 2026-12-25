package com.razz.eva.uow.func

import com.razz.eva.persistence.ConnectionMode.REQUIRE_NEW
import com.razz.eva.persistence.config.ExecutorType
import com.razz.eva.persistence.config.MaxPoolSize
import com.razz.eva.uow.func.PersistenceBaseSpec.Companion.dbConfig
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.jooq.JSON
import org.jooq.JSONB
import org.jooq.Name
import org.jooq.Record
import org.jooq.Select
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.jooq.impl.TableImpl
import java.sql.DriverManager
import java.util.UUID
import java.util.UUID.randomUUID

private class JsonDocuments(alias: Name, aliased: JsonDocuments?) :
    TableImpl<Record>(alias, null, aliased, null, DSL.comment("")) {
    val id = createField(DSL.name("id"), SQLDataType.UUID)!!
    val position = createField(DSL.name("position"), SQLDataType.INTEGER)!!
    val plain = createField(DSL.name("plain"), SQLDataType.JSON)!!
    val data = createField(DSL.name("data"), SQLDataType.JSONB)!!

    override fun `as`(alias: String) = JsonDocuments(DSL.name(alias), this)
}

private val Documents = JsonDocuments(DSL.name("json_documents"), null)

/** Postgres holds the value a repository wrote, and a repository reads the value Postgres holds, on either driver. */
class JsonColumnsSpec : FunSpec({

    val texts = listOf(
        """{"amount": 12345678901234567.89}""",
        """{"rate": 0.12345678901234567890, "nested": [{"rate": -1.10}, 1.0]}""",
        """{"tiny": 1.5E-30, "huge": 1.7976931348623157E400, "zero": 0.00}""",
        """{"id": 12345678901234567890, "count": 7}""",
        """[10.50, "10.50", true, null]""",
        "10.50",
        """"text"""",
        "null",
        "{}",
    )

    fun connection() = dbConfig.nodes.single().let { node ->
        DriverManager.getConnection(
            "jdbc:postgresql://${node.host()}:${node.port()}/${dbConfig.name}",
            "${dbConfig.user}",
            dbConfig.password.showPassword(),
        )
    }

    fun <T> query(sql: String, read: (java.sql.ResultSet) -> T): List<T> = connection().use { connection ->
        val rows = connection.createStatement().executeQuery(sql)
        generateSequence { if (rows.next()) read(rows) else null }.toList()
    }

    // the text Postgres gives for a value it was handed as a literal
    fun asPostgresHas(text: String): String = query("SELECT '$text'::jsonb::text") { it.getString(1) }.single()

    beforeSpec {
        connection().use { connection ->
            connection.createStatement().executeUpdate(
                "CREATE TABLE json_documents (id uuid PRIMARY KEY, position int NOT NULL, plain json, data jsonb)",
            )
        }
    }

    ExecutorType.entries.forEach { executorType ->
        context("on $executorType") {
            val module = TestModule(dbConfig.copy(executorType = executorType, maxPoolSize = MaxPoolSize(1)))
            val dsl = module.dslContext
            afterSpec { module.close() }

            fun insertOf(documents: List<Pair<UUID, String?>>) = dsl.insertQuery(Documents).apply {
                documents.forEachIndexed { position, (id, text) ->
                    if (position > 0) newRecord()
                    addValue(Documents.id, id)
                    addValue(Documents.position, position)
                    addValue(Documents.plain, text?.let(JSON::json))
                    addValue(Documents.data, text?.let(JSONB::jsonb))
                }
            }

            suspend fun store(vararg documents: String?): List<UUID> {
                val rows = documents.map { randomUUID() to it }
                module.transactionManager.inTransaction(REQUIRE_NEW) {
                    module.queryExecutor.executeStore(dsl, insertOf(rows), Documents)
                } shouldHaveSize rows.size
                return rows.map { it.first }
            }

            suspend fun <R : Record> select(select: Select<R>) =
                module.queryExecutor.executeSelect(dsl, select, select.asTable())

            test("a value is stored with every digit, and comes back as Postgres has it") {
                texts.forEach { text ->
                    val id = randomUUID()
                    val stored = module.transactionManager.inTransaction(REQUIRE_NEW) {
                        module.queryExecutor.executeStore(dsl, insertOf(listOf(id to text)), Documents)
                    }.single()
                    val expected = asPostgresHas(text)
                    query("SELECT data::text, plain::jsonb::text FROM json_documents WHERE id = '$id'") {
                        it.getString(1) to it.getString(2)
                    } shouldBe listOf(expected to expected)
                    val read = select(dsl.selectFrom(Documents).where(Documents.id.eq(id))).single()
                    listOf(stored, read).forEach { record ->
                        record.get(Documents.id) shouldBe id
                        record.get(Documents.data)?.data() shouldBe expected
                        asPostgresHas(checkNotNull(record.get(Documents.plain)).data()) shouldBe expected
                    }
                }
            }

            test("a query keeps its aliases, its order and its rows, whatever its shape") {
                val decimals = listOf("""{"n": 1.10}""", """{"n": 2.20}""", """{"n": 3.30}""")
                val ids = store(*decimals.toTypedArray(), null)
                val d = Documents.`as`("d")
                val e = Documents.`as`("e")
                val mine = { table: JsonDocuments -> table.id.`in`(ids) }
                fun data(records: List<Record>, column: Int) =
                    records.map { (it.get(column) as JSONB?)?.data() }
                fun rows() = dsl.select(d.data, d.position).from(d).where(mine(d))
                data(select(rows().orderBy(d.position.desc()).limit(3)), 0) shouldBe
                    listOf(null) + decimals.drop(1).reversed()
                data(select(rows().orderBy(d.position).forUpdate()), 0) shouldBe decimals + null
                val twice = dsl.select(d.data, e.data, e.position).from(d).join(e).on(e.position.eq(d.position.plus(1)))
                    .where(mine(d)).and(mine(e)).orderBy(d.position)
                select(twice).let { data(it, 0) to data(it, 1) } shouldBe (decimals to decimals.drop(1) + null)
                val named = dsl.select(d.data.`as`("found"), DSL.count().over().`as`("total")).from(d)
                    .where(mine(d)).and(d.data.isNotNull).orderBy(DSL.field(DSL.name("found")).desc())
                select(named).let { data(it, 0) to it.map { row -> row.get(1) } } shouldBe
                    (decimals.reversed() to listOf(3, 3, 3))
                val united = dsl.select(d.data).from(d).where(mine(d)).and(d.position.eq(2))
                    .unionAll(dsl.select(e.data).from(e).where(mine(e)).and(e.position.eq(0)))
                    .orderBy(DSL.inline(1))
                data(select(united), 0) shouldBe listOf(decimals[0], decimals[2])
                val cte = DSL.name("result").`as`(dsl.select(d.data, d.position).from(d).where(mine(d)))
                val position = DSL.field(DSL.name("position"), SQLDataType.INTEGER)
                data(select(dsl.with(cte).select(cte.field(0)).from(cte).where(position.eq(1))), 0) shouldBe
                    listOf(decimals[1])
            }

            test("an insert that meets its row updates it, and returns what is stored then") {
                val id = store("""{"n": 1.10}""").single()
                val upsert = insertOf(listOf(id to """{"n": 12345678901234567.80}""")).apply {
                    onConflict(Documents.id)
                    onDuplicateKeyUpdate(true)
                    addValueForUpdate(Documents.data, DSL.excluded(Documents.data))
                }
                val stored = module.transactionManager.inTransaction(REQUIRE_NEW) {
                    module.queryExecutor.executeStore(dsl, upsert, Documents)
                }.single()
                stored.get(Documents.id) shouldBe id
                stored.get(Documents.data)?.data() shouldBe """{"n": 12345678901234567.80}"""
                asPostgresHas(checkNotNull(stored.get(Documents.plain)).data()) shouldBe """{"n": 1.10}"""
            }

            test("an update returns its own columns and expressions") {
                val id = store("""{"n": 1.10}""").single()
                val d = Documents.`as`("d")
                val raised = DSL.field("jsonb_build_object('n', 99999999999999999.10)", SQLDataType.JSONB).`as`("data")
                fun update(text: String) = dsl.updateQuery(d).apply {
                    addValue(d.data, JSONB.jsonb(text))
                    addConditions(d.id.eq(id))
                }
                module.transactionManager.inTransaction(REQUIRE_NEW) {
                    val executor = module.queryExecutor
                    val whole = executor.executeStore(dsl, update("""{"n": 2.20}"""), Documents).single()
                    whole.get(Documents.data) shouldBe JSONB.jsonb("""{"n": 2.20}""")
                    asPostgresHas(checkNotNull(whole.get(Documents.plain)).data()) shouldBe """{"n": 1.10}"""
                    whole.get(Documents.position) shouldBe 0
                    val some = executor
                        .executeStore(dsl, update("""{"n": 3.30}"""), Documents, listOf(Documents.id, raised)).single()
                    some.get(Documents.id) shouldBe id
                    some.get(Documents.data)?.data() shouldBe """{"n": 99999999999999999.10}"""
                    some.get(Documents.plain) shouldBe null
                }
            }
        }
    }
})
