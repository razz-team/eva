package com.razz.eva.repository

import com.razz.eva.domain.DeletableEntity
import com.razz.eva.domain.EntityKey

interface KeyDeletable<E : DeletableEntity, K : EntityKey<E>> {

    suspend fun delete(context: TransactionalContext, key: K): Boolean
}
