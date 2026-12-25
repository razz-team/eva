package com.razz.eva.uow

import com.razz.eva.domain.CreatableEntity
import com.razz.eva.domain.DeletableEntity
import com.razz.eva.domain.EntityKey
import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelId
import com.razz.eva.domain.UpdatableEntity
import com.razz.eva.repository.EntityRepos
import com.razz.eva.repository.ModelRepos
import com.razz.eva.repository.RepositoryWrite
import com.razz.eva.repository.RepositoryWrite.ADD_ENTITY
import com.razz.eva.repository.RepositoryWrite.ADD_MODEL
import com.razz.eva.repository.RepositoryWrite.DELETE_BY_KEY
import com.razz.eva.repository.RepositoryWrite.DELETE_ENTITY
import com.razz.eva.repository.RepositoryWrite.TOUCH_MODEL
import com.razz.eva.repository.RepositoryWrite.UPDATE_ENTITY
import com.razz.eva.repository.RepositoryWrite.UPDATE_MODEL
import com.razz.eva.repository.TransactionalContext
import kotlin.reflect.KClass

/** One write of a flush. [sentAtOnce]: the write behind it can be sent before this one is answered. */
internal class FlushWrite(
    val sentAtOnce: Boolean,
    private val write: suspend (TransactionalContext) -> List<Model<*, *>>,
) {
    suspend operator fun invoke(context: TransactionalContext): List<Model<*, *>> = write(context)
}

/** Collects the writes of a flush in the order they are registered. */
internal class PersistingAccumulator(
    private val modelRepos: ModelRepos,
    private val entityRepos: EntityRepos,
    private val pipelining: Boolean,
) : ModelPersisting, EntityPersisting {

    private val accumulated = mutableListOf<FlushWrite>()

    val writes: List<FlushWrite> get() = accumulated

    override fun <ID : ModelId<out Comparable<*>>, M : Model<ID, *>> add(model: M) {
        val repo = modelRepos.repoFor(model)
        accumulate(ADD_MODEL, repo) { context -> listOf(repo.add(context, model)) }
    }

    override fun <ID : ModelId<out Comparable<*>>, M : Model<ID, *>> update(model: M) {
        val repo = modelRepos.repoFor(model)
        accumulate(UPDATE_MODEL, repo) { context -> listOf(repo.update(context, model)) }
    }

    override fun <ID : ModelId<out Comparable<*>>, M : Model<ID, *>> touch(model: M) {
        val repo = modelRepos.repoFor(model)
        accumulate(TOUCH_MODEL, repo) { context -> listOf(repo.touch(context, model)) }
    }

    override fun <E : CreatableEntity> add(entity: E) {
        val repo = entityRepos.repoFor(entity)
        accumulate(ADD_ENTITY, repo) { context ->
            repo.add(context, entity)
            listOf()
        }
    }

    override fun <E : UpdatableEntity> update(entity: E) {
        val repo = entityRepos.updatableRepoFor(entity)
        accumulate(UPDATE_ENTITY, repo) { context ->
            repo.update(context, entity)
            listOf()
        }
    }

    override fun <E : DeletableEntity> delete(entity: E) {
        val repo = entityRepos.deletableRepoFor(entity)
        accumulate(DELETE_ENTITY, repo) { context ->
            repo.delete(context, entity)
            listOf()
        }
    }

    override fun <E : DeletableEntity, K : EntityKey<E>> delete(key: K, entityClass: KClass<E>) {
        val repo = entityRepos.keyDeletableRepoFor<E, K>(entityClass)
        accumulate(DELETE_BY_KEY, repo) { context ->
            repo.delete(context, key)
            listOf()
        }
    }

    private fun accumulate(
        kind: RepositoryWrite,
        repo: Any,
        write: suspend (TransactionalContext) -> List<Model<*, *>>,
    ) {
        accumulated += FlushWrite(pipelining && kind.sentAtOnceBy(repo), write)
    }
}
