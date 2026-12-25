package com.razz.eva.uow

import com.razz.eva.domain.CreatableEntity
import com.razz.eva.domain.DeletableEntity
import com.razz.eva.domain.EntityKey
import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelId
import com.razz.eva.domain.UpdatableEntity
import com.razz.eva.events.UowEvent
import com.razz.eva.persistence.ConnectionMode
import com.razz.eva.repository.TransactionalContext

sealed class ExecutionStep {

    data class TransactionStarted(val mode: ConnectionMode) : ExecutionStep()

    data class TransactionFinished(val mode: ConnectionMode) : ExecutionStep()

    data class ModelAdded<ID : ModelId<out Comparable<*>>, M : Model<ID, *>>(
        val context: TransactionalContext,
        val model: M,
    ) : ExecutionStep()

    data class ModelUpdated<ID : ModelId<out Comparable<*>>, M : Model<ID, *>>(
        val context: TransactionalContext,
        val model: M,
    ) : ExecutionStep()

    data class ModelTouched<ID : ModelId<out Comparable<*>>, M : Model<ID, *>>(
        val context: TransactionalContext,
        val model: M,
    ) : ExecutionStep()

    data class EntityAdded<E : CreatableEntity>(
        val context: TransactionalContext,
        val entity: E,
    ) : ExecutionStep()

    data class EntityUpdated<E : UpdatableEntity>(
        val context: TransactionalContext,
        val entity: E,
    ) : ExecutionStep()

    data class EntityDeleted<E : DeletableEntity>(
        val context: TransactionalContext,
        val entity: E,
    ) : ExecutionStep()

    data class EntityDeletedByKey<E : DeletableEntity, K : EntityKey<E>>(
        val context: TransactionalContext,
        val key: K,
    ) : ExecutionStep()

    data class UowEventAdded(val uowEvent: UowEvent) : ExecutionStep()

    data class UowEventPublished(val uowEvent: UowEvent) : ExecutionStep()
}
