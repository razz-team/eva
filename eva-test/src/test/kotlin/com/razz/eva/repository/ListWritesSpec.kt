package com.razz.eva.repository

import com.razz.eva.domain.DepartmentId
import com.razz.eva.domain.DeptAggregate
import com.razz.eva.domain.DeptAggregate.Companion.newDeptAggregate
import com.razz.eva.domain.EmployeeId
import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelId
import com.razz.eva.domain.Ration.BUBALEH
import com.razz.eva.domain.Tag
import com.razz.eva.repository.TransactionalContext.Companion.transactionalContext
import com.razz.eva.test.repository.RepositorySpec
import com.razz.eva.test.repository.WritableEntityRepository
import com.razz.eva.test.repository.WritableModelRepository
import com.razz.eva.test.repository.add
import com.razz.eva.test.repository.update
import com.razz.eva.uow.ExecutionStep
import com.razz.eva.uow.ExecutionStep.EntityAdded
import com.razz.eva.uow.ExecutionStep.EntityUpdated
import com.razz.eva.uow.ExecutionStep.ModelAdded
import com.razz.eva.uow.ExecutionStep.ModelUpdated
import com.razz.eva.uow.SpyKeyDeletableEntityRepo
import com.razz.eva.uow.SpyModelRepo
import io.kotest.matchers.shouldBe
import java.util.UUID.randomUUID

class ListWritesSpec : RepositorySpec(TestEvaRepositoryHelper, {

    val tagRepo = TagRepository(executor, dslContext)
    val deptRepo = DeptAggregateRepository(executor, dslContext, EmployeeRepository(executor, dslContext))

    fun unique() = randomUUID().toString().take(12)
    fun tags() = List(2) { Tag.tag(randomUUID(), "name", "$it") }
    suspend fun stored(tags: List<Tag>) = tags.map { tagRepo.findBySubjectAndName(it.subjectId, it.name) }

    Given("Entities in a list") {
        val tags = tags()
        val changed = tags.map { it.copy(value = "changed ${it.value}") }

        When("A spec adds and updates them through their repository") {
            val added = inTransaction { tagRepo.add(it, tags) }
            val storedFirst = stored(tags)
            val updated = inTransaction { tagRepo.update(it, changed) }

            Then("Each is stored and returned, in the order of the list") {
                added shouldBe tags
                storedFirst shouldBe tags
                updated shouldBe changed
                stored(tags) shouldBe changed
            }
        }
    }

    Given("Repositories that record what they write") {
        val steps = mutableListOf<ExecutionStep>()
        val context = transactionalContext(now)
        val tags = tags()
        val depts = List(2) { newDeptAggregate(unique(), EmployeeId(), BUBALEH) }

        When("A spec adds and updates lists through them") {
            val entities = SpyKeyDeletableEntityRepo<Tag, Tag.Key>(steps)
            entities.add(context, tags)
            entities.update(context, tags)
            @Suppress("UNCHECKED_CAST")
            val models = depts as List<Model<ModelId<Comparable<Any>>, *>>
            SpyModelRepo(steps).add(context, models)
            SpyModelRepo(steps).update(context, models)

            Then("They write one by one, in the order of the list") {
                steps shouldBe tags.map { EntityAdded(context, it) } + tags.map { EntityUpdated(context, it) } +
                    depts.map { ModelAdded(context, it) } + depts.map { ModelUpdated(context, it) }
            }
        }
    }

    Given("A writable repository of entities") {
        val writable = WritableEntityRepository(
            TestEvaRepositoryHelper.txnManager,
            clock,
            EntityRepos(Tag::class hasEntityRepo tagRepo),
        )
        val tags = tags()
        val changed = tags.map { it.copy(value = "changed ${it.value}") }

        When("A spec adds, updates and deletes a list, one of it not stored") {
            val added = writable.add(tags)
            val updated = writable.update(changed)
            val storedThen = stored(tags)
            val deleted = writable.delete(tags + Tag.tag(randomUUID(), "name", "missing"))

            Then("Each is written, and only those that were stored count as deleted") {
                added shouldBe tags
                updated shouldBe changed
                storedThen shouldBe changed
                deleted shouldBe 2
                stored(tags) shouldBe listOf(null, null)
            }
        }
    }

    Given("A writable repository of models") {
        @Suppress("UNCHECKED_CAST")
        val writable = WritableModelRepository(
            TestEvaRepositoryHelper.txnManager,
            clock,
            ModelRepos(DeptAggregate::class hasRepo (deptRepo as ModelRepository<DepartmentId, DeptAggregate<*>>)),
        )
        val depts = List(2) { newDeptAggregate(unique(), EmployeeId(), BUBALEH) }

        When("A spec adds and updates a list of them") {
            val added = writable.add(depts)
            val renamed = writable.update(added.map { it.rename("New ${it.name}") })

            Then("Each is stored and returned, in the order of the list") {
                added.map { it.name } shouldBe depts.map { it.name }
                renamed.map { it.name } shouldBe depts.map { "New ${it.name}" }
                depts.map { deptRepo.find(it.id())?.name } shouldBe depts.map { "New ${it.name}" }
            }
        }
    }
})
