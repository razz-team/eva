package com.razz.eva.repository

import com.razz.eva.domain.Tag
import com.razz.eva.persistence.executor.FakeMemorizingQueryExecutor
import com.razz.eva.persistence.executor.FakeMemorizingQueryExecutor.ExecutionStep.StoreExecuted
import com.razz.eva.persistence.executor.QueryExecutor
import com.razz.eva.repository.TransactionalContext.Companion.transactionalContext
import com.razz.eva.test.schema.tables.records.TagRecord
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeTypeOf
import org.jooq.DMLQuery
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.SQLDialect.POSTGRES
import org.jooq.impl.DSL
import java.time.Instant
import java.util.UUID.randomUUID

class ListWritesSpec : FunSpec({

    val context = transactionalContext(Instant.EPOCH)
    val tags = List(2) { Tag.tag(randomUUID(), "name", "$it") }
    val records = tags.map { TagRecord(it.subjectId, it.name, it.value) }

    fun repository(executor: QueryExecutor) = TagRepository(executor, DSL.using(POSTGRES))

    test("a list of entities is added in one statement") {
        val executor = FakeMemorizingQueryExecutor()
        executor.expectQueryFor(*records.toTypedArray())
        repository(executor).add(context, tags) shouldBe tags
        executor.executionHistory.single().shouldBeTypeOf<StoreExecuted>()
    }

    test("a list of entities is updated one by one, in its order") {
        val executor = FakeMemorizingQueryExecutor()
        // the executor answers with the last expected record first
        records.reversed().forEach { executor.expectQueryFor(it) }
        repository(executor).update(context, tags) shouldBe tags
        executor.executionHistory.map { it.shouldBeTypeOf<StoreExecuted>().jooqQuery.bindValues.first() } shouldBe
            tags.map { it.subjectId }
    }

    test("a list of entities or keys is deleted one by one, and those that were there are counted") {
        val keys = tags.map { Tag.Key(it.subjectId, it.name) }
        listOf<suspend (TagRepository) -> Int>(
            { it.delete(context, tags) },
            { it.delete(context, keys) },
        ).forEach { delete ->
            val deleted = mutableListOf<Any?>()
            val firstIsThere = object : QueryExecutor by FakeMemorizingQueryExecutor() {
                override suspend fun <R : Record> executeQuery(dslContext: DSLContext, jooqQuery: DMLQuery<R>): Int {
                    deleted += jooqQuery.bindValues.first()
                    return if (deleted.size == 1) 1 else 0
                }
            }
            delete(repository(firstIsThere)) shouldBe 1
            deleted shouldBe tags.map { it.subjectId }
        }
    }

    test("an empty list is updated and deleted with no statement") {
        val executor = FakeMemorizingQueryExecutor()
        repository(executor).update(context, listOf()) shouldBe listOf()
        repository(executor).delete(context, listOf<Tag>()) shouldBe 0
        repository(executor).delete(context, listOf<Tag.Key>()) shouldBe 0
        executor.executionHistory shouldBe listOf()
    }
})
