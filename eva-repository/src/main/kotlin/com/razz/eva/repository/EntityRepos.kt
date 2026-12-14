package com.razz.eva.repository

import com.razz.eva.domain.CreatableEntity
import com.razz.eva.domain.DeletableEntity
import com.razz.eva.domain.EntityKey
import com.razz.eva.domain.OwnedEntity
import com.razz.eva.domain.UpdatableEntity
import kotlin.reflect.KClass

class EntityRepos(
    vararg repos: ClassToRepo<*>,
) {
    data class ClassToRepo<E : CreatableEntity> internal constructor(
        val entityClass: KClass<out E>,
        val repository: EntityRepository<E>,
    ) {
        internal fun withSealedSubclasses(): List<ClassToRepo<out E>> = entityClass.sealedSubclasses
            .flatMap { sealedClass -> ClassToRepo(sealedClass, repository).withSealedSubclasses() }
            .plus(this)

        internal fun toPair() = entityClass to repository
    }

    private val classToRepo = repos
        .flatMap { it.withSealedSubclasses() }.associate { it.toPair() }

    // An owned entity is written by key, through the repository its aggregate repository loads it with.
    init {
        for ((entityClass, repository) in classToRepo) {
            val owned = OwnedEntity::class.java.isAssignableFrom(entityClass.java)
            check(!owned || repository is JooqOwnedEntityRepository<*, *, *>) {
                "${entityClass.simpleName} is owned by an aggregate, and is registered with a repository that is " +
                    "not a JooqOwnedEntityRepository: register a JooqOwnedEntityRepository for it"
            }
        }
        for (repository in classToRepo.values.filterIsInstance<JooqOwnedEntityRepository<*, *, *>>()) {
            check(classToRepo[repository.entityClass] === repository) {
                val entityName = repository.entityClass.simpleName
                "A JooqOwnedEntityRepository of $entityName is registered, and $entityName is not registered with " +
                    "it: register $entityName::class hasEntityRepo with its repository"
            }
        }
    }

    fun <E : CreatableEntity> repoFor(entity: E): EntityRepository<E> {
        val repo = classToRepo[entity::class] ?: throw EntityRepositoryNotFoundException(entity)
        @Suppress("UNCHECKED_CAST")
        return repo as EntityRepository<E>
    }

    fun <E : UpdatableEntity> updatableRepoFor(entity: E): UpdatableEntityRepository<E> {
        val repo = classToRepo[entity::class] ?: throw EntityRepositoryNotFoundException(entity)
        if (repo !is UpdatableEntityRepository<*>) {
            throw IllegalStateException("Repository for ${entity::class} does not support updates")
        }
        @Suppress("UNCHECKED_CAST")
        return repo as UpdatableEntityRepository<E>
    }

    fun <E : DeletableEntity> deletableRepoFor(entity: E): DeletableEntityRepository<E> {
        val repo = classToRepo[entity::class] ?: throw EntityRepositoryNotFoundException(entity)
        if (repo !is DeletableEntityRepository<*>) {
            throw IllegalStateException("Repository for ${entity::class} does not support deletion")
        }
        @Suppress("UNCHECKED_CAST")
        return repo as DeletableEntityRepository<E>
    }

    fun <E : DeletableEntity, K : EntityKey<E>> keyDeletableRepoFor(entityClass: KClass<E>): KeyDeletable<E, K> {
        val repo = classToRepo[entityClass] ?: throw EntityRepositoryNotFoundException(entityClass)
        if (repo !is KeyDeletable<*, *>) {
            throw IllegalStateException(
                "Repository for $entityClass does not support key-based deletion. " +
                    "Implement KeyDeletable interface to enable this feature.",
            )
        }
        @Suppress("UNCHECKED_CAST")
        return repo as KeyDeletable<E, K>
    }
}

class EntityRepositoryNotFoundException : IllegalStateException {
    constructor(entity: CreatableEntity) : super("Repository is not found for entity: $entity")
    constructor(entityClass: KClass<*>) : super("Repository is not found for entity class: $entityClass")
}

infix fun <E : CreatableEntity, S : E> KClass<S>.hasEntityRepo(repository: EntityRepository<E>) =
    EntityRepos.ClassToRepo(this, repository)
