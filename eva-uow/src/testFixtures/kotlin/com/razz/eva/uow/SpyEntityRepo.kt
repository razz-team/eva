package com.razz.eva.uow

import com.razz.eva.domain.CreatableEntity
import com.razz.eva.domain.DeletableEntity
import com.razz.eva.domain.EntityKey
import com.razz.eva.repository.DeletableEntityRepository
import com.razz.eva.repository.EntityRepository
import com.razz.eva.repository.KeyDeletable
import com.razz.eva.repository.TransactionalContext
import com.razz.eva.uow.ExecutionStep.EntityAdded
import com.razz.eva.uow.ExecutionStep.EntityDeleted
import com.razz.eva.uow.ExecutionStep.EntityDeletedByKey
import com.razz.eva.uow.ExecutionStep.EntityUpdated

class SpyKeyDeletableEntityRepo<E : DeletableEntity, K : EntityKey<E>>(
    private val history: MutableList<ExecutionStep>,
) : DeletableEntityRepository<E>, KeyDeletable<E, K> {

    override suspend fun add(context: TransactionalContext, entity: E): E {
        history.add(EntityAdded(context, entity))
        return entity
    }

    override suspend fun add(context: TransactionalContext, entities: List<E>): List<E> =
        entities.map { add(context, it) }

    override suspend fun update(context: TransactionalContext, entity: E): E {
        history.add(EntityUpdated(context, entity))
        return entity
    }

    override suspend fun delete(context: TransactionalContext, entity: E): Boolean {
        history.add(EntityDeleted(context, entity))
        return true
    }

    override suspend fun delete(context: TransactionalContext, key: K): Boolean {
        history.add(EntityDeletedByKey(context, key))
        return true
    }
}

class SpyCreatableEntityRepo(
    private val history: MutableList<ExecutionStep>,
) : EntityRepository<CreatableEntity> {

    override suspend fun add(context: TransactionalContext, entity: CreatableEntity): CreatableEntity {
        history.add(EntityAdded(context, entity))
        return entity
    }

    override suspend fun add(context: TransactionalContext, entities: List<CreatableEntity>): List<CreatableEntity> =
        entities.map { add(context, it) }
}
