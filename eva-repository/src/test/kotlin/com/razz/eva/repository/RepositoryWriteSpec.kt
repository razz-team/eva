package com.razz.eva.repository

import com.razz.eva.domain.Tag
import com.razz.eva.persistence.executor.FakeMemorizingQueryExecutor
import com.razz.eva.persistence.executor.PipeliningQueryExecutor
import com.razz.eva.persistence.executor.QueryExecutor
import com.razz.eva.repository.RepositoryWrite.ADD_ENTITY
import com.razz.eva.repository.RepositoryWrite.ADD_MODEL
import com.razz.eva.repository.RepositoryWrite.DELETE_BY_KEY
import com.razz.eva.repository.RepositoryWrite.DELETE_ENTITY
import com.razz.eva.repository.RepositoryWrite.TOUCH_MODEL
import com.razz.eva.repository.RepositoryWrite.UPDATE_ENTITY
import com.razz.eva.repository.RepositoryWrite.UPDATE_MODEL
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.SQLDialect.POSTGRES
import org.jooq.StoreQuery
import org.jooq.Table
import org.jooq.impl.DSL

class RepositoryWriteSpec : FunSpec({

    val dslContext = DSL.using(POSTGRES)
    val sequential = FakeMemorizingQueryExecutor()
    val pipelining = object : PipeliningQueryExecutor, QueryExecutor by sequential {
        override suspend fun <RIN : Record, ROUT : Record> executeStoreOrAbort(
            dslContext: DSLContext,
            jooqQuery: StoreQuery<RIN>,
            table: Table<ROUT>,
        ): List<ROUT> = executeStore(dslContext, jooqQuery, table)
    }
    val models = listOf(ADD_MODEL, UPDATE_MODEL, TOUCH_MODEL)
    val entities = listOf(ADD_ENTITY, UPDATE_ENTITY, DELETE_ENTITY, DELETE_BY_KEY)

    fun sentAtOnce(repository: Any, writes: List<RepositoryWrite>) = writes.filter { it.sentAtOnceBy(repository) }

    test("a repository that overrides no write of eva's sends each of them at once") {
        val employees = EmployeeRepository(pipelining, dslContext)
        sentAtOnce(employees, models) shouldBe models
        sentAtOnce(DeptAggregateRepository(pipelining, dslContext, employees), models) shouldBe models
        sentAtOnce(TagRepository(pipelining, dslContext), entities) shouldBe entities
        JooqEventRepository(pipelining, dslContext).sendsAtOnce() shouldBe true
    }

    test("a write that a class below eva's overrides is not sent at once, the others are") {
        sentAtOnce(DepartmentRepository(pipelining, dslContext), models) shouldBe listOf(ADD_MODEL, TOUCH_MODEL)
        val tags = object : TagRepository(pipelining, dslContext) {
            override suspend fun add(context: TransactionalContext, entity: Tag): Tag = super.add(context, entity)
            override suspend fun delete(context: TransactionalContext, key: Tag.Key): Boolean =
                super.delete(context, key)
        }
        sentAtOnce(tags, entities) shouldBe listOf(UPDATE_ENTITY, DELETE_ENTITY)
    }

    test("nothing is sent at once through an executor that does not pipeline, a wrapped one included") {
        val wrapped = object : QueryExecutor by pipelining {}
        listOf(sequential, wrapped).forEach { executor ->
            sentAtOnce(EmployeeRepository(executor, dslContext), models) shouldBe listOf()
            sentAtOnce(TagRepository(executor, dslContext), entities) shouldBe listOf()
            JooqEventRepository(executor, dslContext).sendsAtOnce() shouldBe false
        }
    }

    test("a repository that is not built on eva's bases is not sent at once") {
        val own = JooqEventRepository(pipelining, dslContext)
        val events = object : EventRepository by own {}
        events.sendsAtOnce() shouldBe false
        val tags = object : EntityRepository<Tag> by TagRepository(pipelining, dslContext) {}
        sentAtOnce(tags, listOf(ADD_ENTITY)) shouldBe listOf()
    }
})
