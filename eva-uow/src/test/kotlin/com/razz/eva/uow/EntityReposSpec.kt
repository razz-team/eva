package com.razz.eva.uow

import com.razz.eva.domain.DepartmentId
import com.razz.eva.domain.DepartmentId.Companion.randomDepartmentId
import com.razz.eva.domain.DeptBadge
import com.razz.eva.domain.EmployeeId
import com.razz.eva.domain.EntityKey
import com.razz.eva.domain.OwnedEntity
import com.razz.eva.domain.Ration
import com.razz.eva.domain.RationAllocation
import com.razz.eva.domain.Tag
import com.razz.eva.repository.DeptBadgeRepository
import com.razz.eva.repository.EntityRepos
import com.razz.eva.repository.EntityRepository
import com.razz.eva.repository.EntityRepositoryNotFoundException
import com.razz.eva.repository.JooqOwnedEntityRepository
import com.razz.eva.repository.KeyDeletable
import com.razz.eva.repository.RationAllocationRepository
import com.razz.eva.repository.TagRepository
import com.razz.eva.repository.hasEntityRepo
import com.razz.eva.test.schema.Tables.DEPT_BADGES
import com.razz.eva.test.schema.tables.records.DeptBadgesRecord
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import java.time.LocalDate
import java.util.UUID.randomUUID

class EntityReposSpec : BehaviorSpec({

    Given("EntityRepos is configured for Tag and RationAllocation") {
        val tagRepo = TagRepository(mockk(), mockk())
        val rationAllocationRepo = RationAllocationRepository(mockk(), mockk())

        val entityRepos = EntityRepos(
            Tag::class hasEntityRepo tagRepo,
            RationAllocation::class hasEntityRepo rationAllocationRepo,
        )

        And("Tag entity is defined") {
            val tag = Tag.environmentTag(randomUUID(), "production")

            When("Principal gets repository for entity") {
                val repo = entityRepos.repoFor(tag)

                Then("Principal should get a correct repository") {
                    repo shouldBe tagRepo
                }
            }

            When("Principal gets deletable repository for entity") {
                val repo = entityRepos.deletableRepoFor(tag)

                Then("Principal should get a correct deletable repository") {
                    repo shouldBe tagRepo
                }
            }
        }

        And("RationAllocation entity is defined") {
            val allocation = RationAllocation.allocation(
                employeeId = EmployeeId(randomUUID()),
                ration = Ration.BUBALEH,
                effectiveDate = LocalDate.now(),
                quantity = 5,
            )

            When("Principal gets repository for entity") {
                val repo = entityRepos.repoFor(allocation)

                Then("Principal should get a correct repository") {
                    repo shouldBe rationAllocationRepo
                }
            }

            When("Principal tries to get deletable repository for non-deletable entity") {
                val getDeletableRepo = {
                    entityRepos.deletableRepoFor(allocation as com.razz.eva.domain.DeletableEntity)
                }

                Then("Principal should get an exception") {
                    shouldThrow<ClassCastException> {
                        @Suppress("UNCHECKED_CAST")
                        getDeletableRepo()
                    }
                }
            }
        }
    }

    Given("EntityRepos is configured only for Tag") {
        val tagRepo = TagRepository(mockk(), mockk())

        val entityRepos = EntityRepos(
            Tag::class hasEntityRepo tagRepo,
        )

        And("RationAllocation entity is defined") {
            val allocation = RationAllocation.allocation(
                employeeId = EmployeeId(randomUUID()),
                ration = Ration.BUBALEH,
                effectiveDate = LocalDate.now(),
                quantity = 5,
            )

            When("Principal tries to get repository for unconfigured entity") {
                val getRepo = {
                    entityRepos.repoFor(allocation)
                }

                Then("Principal should get EntityRepositoryNotFoundException") {
                    val ex = shouldThrow<EntityRepositoryNotFoundException> {
                        getRepo()
                    }
                    ex.message shouldBe "Repository is not found for entity: $allocation"
                }
            }
        }
    }

    Given("Empty EntityRepos") {
        val entityRepos = EntityRepos()

        And("Tag entity is defined") {
            val tag = Tag.tag(randomUUID(), "test", "value")

            When("Principal tries to get repository") {
                val getRepo = {
                    entityRepos.repoFor(tag)
                }

                Then("Principal should get EntityRepositoryNotFoundException") {
                    shouldThrow<EntityRepositoryNotFoundException> {
                        getRepo()
                    }
                }
            }
        }
    }

    Given("EntityRepos is configured with KeyDeletable Tag repository") {
        val tagRepo = TagRepository(mockk(), mockk())

        val entityRepos = EntityRepos(
            Tag::class hasEntityRepo tagRepo,
        )

        When("Principal gets key deletable repository for Tag class") {
            val repo = entityRepos.keyDeletableRepoFor(Tag::class)

            Then("Principal should get a KeyDeletable repository") {
                repo.shouldBeInstanceOf<KeyDeletable<Tag, Tag.Key>>()
                repo shouldBe tagRepo
            }
        }
    }

    Given("EntityRepos without configured repository for entity class") {
        val tagRepo = TagRepository(mockk(), mockk())

        val entityRepos = EntityRepos(
            Tag::class hasEntityRepo tagRepo,
        )

        data class UnregisteredTag(val id: String) : com.razz.eva.domain.DeletableEntity()

        When("Principal tries to get key deletable repository for unconfigured class") {
            val getRepo = {
                entityRepos.keyDeletableRepoFor(UnregisteredTag::class)
            }

            Then("Principal should get EntityRepositoryNotFoundException") {
                shouldThrow<EntityRepositoryNotFoundException> {
                    getRepo()
                }
            }
        }
    }

    Given("Owned entity classes and their repositories") {
        val badgeRepo = DeptBadgeRepository(mockk(), mockk())
        val medalRepo = object : JooqOwnedEntityRepository<Medal, Medal.Key, DeptBadgesRecord>(
            mockk(), mockk(), DEPT_BADGES, Medal::class,
        ) {
            override fun toRecord(entity: Medal) = error("not written")
            override fun fromRecord(record: DeptBadgesRecord) = error("not read")
            override fun keyCondition(key: Medal.Key) = error("not written")
        }

        When("An owned class is registered with its JooqOwnedEntityRepository") {
            val entityRepos = EntityRepos(DeptBadge::class hasEntityRepo badgeRepo)

            Then("Every lookup finds it") {
                val badge = DeptBadge(randomDepartmentId(), "gold", 1)
                entityRepos.repoFor(badge) shouldBe badgeRepo
                entityRepos.deletableRepoFor(badge) shouldBe badgeRepo
                entityRepos.keyDeletableRepoFor<DeptBadge, DeptBadge.Key>(DeptBadge::class) shouldBe badgeRepo
            }
        }

        When("An owned class is registered with a plain repository") {
            val register = { EntityRepos(DeptBadge::class hasEntityRepo mockk<EntityRepository<DeptBadge>>()) }

            Then("EntityRepos refuses it") {
                shouldThrow<IllegalStateException> { register() }.message shouldBe "DeptBadge is owned by an " +
                    "aggregate, and is registered with a repository that is not a JooqOwnedEntityRepository: " +
                    "register a JooqOwnedEntityRepository for it"
            }
        }

        When("A sealed owned class is registered with a plain repository") {
            val register = { EntityRepos(Medal::class hasEntityRepo mockk<EntityRepository<Medal>>()) }

            Then("EntityRepos refuses it, for its subclasses too") {
                shouldThrow<IllegalStateException> { register() }.message shouldEndWith "Medal is owned by an " +
                    "aggregate, and is registered with a repository that is not a JooqOwnedEntityRepository: " +
                    "register a JooqOwnedEntityRepository for it"
            }
        }

        When("A sealed owned class is registered with its JooqOwnedEntityRepository") {
            val entityRepos = EntityRepos(Medal::class hasEntityRepo medalRepo)

            Then("Its subclasses find it") {
                entityRepos.repoFor(GoldMedal(randomDepartmentId())) shouldBe medalRepo
                entityRepos.repoFor(SilverMedal(randomDepartmentId())) shouldBe medalRepo
            }
        }

        When("A JooqOwnedEntityRepository is registered for a subclass of its entity class only") {
            val register = { EntityRepos(GoldMedal::class hasEntityRepo medalRepo) }

            Then("EntityRepos refuses it") {
                shouldThrow<IllegalStateException> { register() }.message shouldBe "A JooqOwnedEntityRepository of " +
                    "Medal is registered, and Medal is not registered with it: register Medal::class hasEntityRepo " +
                    "with its repository"
            }
        }
    }
})

private sealed class Medal : OwnedEntity<DepartmentId, Medal.Key>() {

    data class Key(val departmentId: DepartmentId, val kind: String) : EntityKey<Medal>
}

private data class GoldMedal(val departmentId: DepartmentId) : Medal() {
    override fun ownerId() = departmentId
    override fun key() = Key(departmentId, "gold")
}

private data class SilverMedal(val departmentId: DepartmentId) : Medal() {
    override fun ownerId() = departmentId
    override fun key() = Key(departmentId, "silver")
}
