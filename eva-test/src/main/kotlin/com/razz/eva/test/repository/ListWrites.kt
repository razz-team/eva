package com.razz.eva.test.repository

import com.razz.eva.domain.CreatableEntity
import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelId
import com.razz.eva.domain.UpdatableEntity
import com.razz.eva.repository.EntityRepository
import com.razz.eva.repository.ModelRepository
import com.razz.eva.repository.TransactionalContext
import com.razz.eva.repository.UpdatableEntityRepository

/** Writes [models] one by one, in their order, as the other functions of this file do. */
suspend fun <MID : ModelId<out Comparable<*>>, M : Model<MID, *>, ME : M> ModelRepository<MID, M>.add(
    context: TransactionalContext,
    models: List<ME>,
): List<ME> = models.map { add(context, it) }

suspend fun <MID : ModelId<out Comparable<*>>, M : Model<MID, *>, ME : M> ModelRepository<MID, M>.update(
    context: TransactionalContext,
    models: List<ME>,
): List<ME> = models.map { update(context, it) }

suspend fun <E : CreatableEntity> EntityRepository<E>.add(
    context: TransactionalContext,
    entities: List<E>,
): List<E> = entities.map { add(context, it) }

suspend fun <E : UpdatableEntity> UpdatableEntityRepository<E>.update(
    context: TransactionalContext,
    entities: List<E>,
): List<E> = entities.map { update(context, it) }
