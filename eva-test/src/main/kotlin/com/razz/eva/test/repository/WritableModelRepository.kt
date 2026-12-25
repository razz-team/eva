package com.razz.eva.test.repository

import com.razz.eva.domain.Aggregate
import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelEvent
import com.razz.eva.domain.ModelId
import com.razz.eva.persistence.ConnectionMode.REQUIRE_NEW
import com.razz.eva.persistence.TransactionManager
import com.razz.eva.repository.ModelRepos
import com.razz.eva.repository.TransactionalContext
import java.time.Clock
import java.time.Instant

/**
 * Writes models straight through their repositories, for seeding a spec. A repository writes an aggregate's root only,
 * so an aggregate whose owned entities carry changes is refused: write it through a unit of work.
 */
class WritableModelRepository(
    private val txnManager: TransactionManager<*>,
    private val clock: Clock,
    private val modelRepos: ModelRepos,
) {

    suspend fun <R> inTransaction(
        txStartedAt: Instant,
        block: suspend (context: TransactionalContext) -> R,
    ): R {
        val context = TransactionalContext.transactionalContext(txStartedAt)
        return txnManager.inTransaction(REQUIRE_NEW) { _ ->
            block(context)
        }
    }

    suspend fun <ID : ModelId<out Comparable<*>>, E : ModelEvent<ID>, M : Model<ID, E>> add(
        model: M,
        txStartedAt: Instant = clock.instant(),
    ): M = inTransaction(txStartedAt) {
        checkNoOwnedEntityChanges(model)
        modelRepos.repoFor(model).add(it, model)
    }

    suspend fun <ID : ModelId<out Comparable<*>>, E : ModelEvent<ID>, M : Model<ID, E>> add(
        models: List<M>,
        txStartedAt: Instant = clock.instant(),
    ): List<M> = inTransaction(txStartedAt) {
        models.forEach(::checkNoOwnedEntityChanges)
        modelRepos.repoFor(models.first()).add(it, models)
    }

    suspend fun <ID : ModelId<out Comparable<*>>, E : ModelEvent<ID>, M : Model<ID, E>> update(
        model: M,
        txStartedAt: Instant = clock.instant(),
    ): M = inTransaction(txStartedAt) {
        checkNoOwnedEntityChanges(model)
        modelRepos.repoFor(model).update(it, model)
    }

    suspend fun <ID : ModelId<out Comparable<*>>, E : ModelEvent<ID>, M : Model<ID, E>> update(
        models: List<M>,
        txStartedAt: Instant = clock.instant(),
    ): List<M> = inTransaction(txStartedAt) {
        models.forEach(::checkNoOwnedEntityChanges)
        modelRepos.repoFor(models.first()).update(it, models)
    }

    private fun checkNoOwnedEntityChanges(model: Model<*, *>) {
        val changed = (model as? Aggregate<*, *>)?.ownedEntities()?.firstOrNull { !it.changes().isEmpty }
        check(changed == null) {
            "Aggregate [${model.id().stringValue()}] holds ${changed?.entityClass?.simpleName} entities with " +
                "changes, which a repository does not write: write it through a unit of work"
        }
    }
}
