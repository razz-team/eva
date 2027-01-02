package com.razz.eva.repository

import com.razz.eva.domain.Tag
import com.razz.eva.persistence.executor.QueryExecutor
import com.razz.eva.test.schema.tables.records.TagRecord
import org.jooq.Condition
import org.jooq.DSLContext
import java.util.UUID
import com.razz.eva.test.schema.tables.Tag as TagTable

open class TagRepository(
    private val qe: QueryExecutor,
    private val dsl: DSLContext,
) : JooqKeyDeletableEntityRepository<Tag, Tag.Key, TagRecord>(qe, dsl, TagTable.TAG) {

    override fun toRecord(entity: Tag): TagRecord =
        TagRecord(entity.subjectId, entity.name, entity.value)

    override fun fromRecord(record: TagRecord): Tag =
        Tag(record.subjectId, record.name, record.value)

    override fun entityCondition(entity: Tag): Condition =
        TagTable.TAG.SUBJECT_ID.eq(entity.subjectId)
            .and(TagTable.TAG.NAME.eq(entity.name))

    override fun keyCondition(key: Tag.Key): Condition =
        TagTable.TAG.SUBJECT_ID.eq(key.subjectId)
            .and(TagTable.TAG.NAME.eq(key.name))

    suspend fun listBySubject(subjectId: UUID): List<Tag> =
        listAllWhere(TagTable.TAG.SUBJECT_ID.eq(subjectId), limit = 1_000)

    suspend fun listBySubjects(subjectIds: List<UUID>): Map<UUID, List<Tag>> {
        if (subjectIds.isEmpty()) return mapOf()
        val tags = listAllWhere(
            condition = TagTable.TAG.SUBJECT_ID.`in`(subjectIds), limit = 1_000
        )
        return tags.groupBy { it.subjectId }
    }

    suspend fun findBySubjectAndName(subjectId: UUID, name: String): Tag? =
        findOneWhere(TagTable.TAG.SUBJECT_ID.eq(subjectId).and(TagTable.TAG.NAME.eq(name)))

    suspend fun findFirstBySubject(subjectId: UUID): Tag? {
        val select = dsl.selectFrom(TagTable.TAG)
            .where(TagTable.TAG.SUBJECT_ID.eq(subjectId))
            .orderBy(TagTable.TAG.NAME.asc())
        return firstRecord(select)?.let(::fromRecord)
    }

    suspend fun existsForSubject(subjectId: UUID): Boolean =
        existsWhere(TagTable.TAG.SUBJECT_ID.eq(subjectId))

    suspend fun countBySubjects(subjectIds: List<UUID>): Map<UUID, Long> =
        countByGroup(TagTable.TAG.SUBJECT_ID, TagTable.TAG.SUBJECT_ID.`in`(subjectIds))

    suspend fun deleteBySubject(
        @Suppress("UNUSED_PARAMETER") context: TransactionalContext,
        subjectId: UUID,
    ): Int {
        val deleteQuery = dsl.deleteFrom(TagTable.TAG)
            .where(TagTable.TAG.SUBJECT_ID.eq(subjectId))
        return qe.executeQuery(dslContext = dsl, jooqQuery = deleteQuery)
    }
}
