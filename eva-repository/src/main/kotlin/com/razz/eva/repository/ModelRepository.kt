package com.razz.eva.repository

import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelId

interface ModelRepository<MID : ModelId<out Comparable<*>>, M : Model<MID, *>> {

    suspend fun find(id: MID): M?

    suspend fun list(ids: Collection<MID>): List<M>

    /**
     * This method meant to be used only by
     * [com.razz.eva.uow.ModelPersisting#add]
     * sadly we don't have a way (yet) to encapsulate it
     * for test purposes use
     * @see [com.razz.eva.uow.ModelPersisting]
     */
    suspend fun <ME : M> add(context: TransactionalContext, model: ME): ME

    suspend fun <ME : M> add(context: TransactionalContext, models: List<ME>): List<ME>

    /**
     * This method meant to be used only by
     * [com.razz.eva.uow.ModelPersisting#update]
     * sadly we don't have a way (yet) to encapsulate it
     * for test purposes use
     * @see [com.razz.eva.uow.ModelPersisting]
     */
    suspend fun <ME : M> update(context: TransactionalContext, model: ME): ME

    suspend fun <ME : M> update(context: TransactionalContext, models: List<ME>): List<ME> =
        models.map { update(context, it) }

    /**
     * Moves the stored version of [model] on by one and writes nothing else, so the write fails with a stale record
     * when the stored version is no longer [model]'s. [model] must be stored, with no unsaved changes. Returns the
     * model as stored after the write. Meant to be used only by [com.razz.eva.uow.ModelPersisting#touch].
     */
    suspend fun <ME : M> touch(context: TransactionalContext, model: ME): ME
}
