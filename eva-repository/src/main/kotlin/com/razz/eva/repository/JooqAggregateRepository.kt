package com.razz.eva.repository

import com.razz.eva.domain.Aggregate
import com.razz.eva.domain.EntityKey
import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelEvent
import com.razz.eva.domain.ModelId
import com.razz.eva.domain.ModelState.PersistentState
import com.razz.eva.domain.OwnedEntities
import com.razz.eva.domain.OwnedEntity
import com.razz.eva.persistence.executor.QueryExecutor
import com.razz.jooq.record.BaseEntityRecord
import com.razz.jooq.record.BaseModelRecord
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Table
import org.jooq.TableField
import org.jooq.impl.DSL
import java.time.Instant
import kotlin.reflect.KClass

/**
 * Loads the models the aggregates of one read own. The parents carry their ids and root columns only: their owned
 * models are empty, and their owned entities hold nothing.
 */
fun interface OwnedModelSpec<MID : ModelId<out Comparable<*>>, A : Aggregate<MID, *>> {
    suspend fun loadForParents(parents: List<A>): Map<MID, List<Model<*, *>>>
}

/**
 * The repository of an [Aggregate]. A read loads each aggregate's owned models through [ownedModelSpecs] and its owned
 * entities through [ownedEntitySpecs], one load per spec for all the aggregates of the read, and hands them to
 * [fromRecord] as an [Owned]. An aggregate always loads what it owns: there is no root-only read.
 */
@Suppress("LongParameterList")
abstract class JooqAggregateRepository<ID, MID, A, AE, R>(
    queryExecutor: QueryExecutor,
    private val dslContext: DSLContext,
    private val table: Table<R>,
    @Suppress("UNCHECKED_CAST")
    private val tableId: TableField<R, ID> = requireNotNull(table.primaryKey).fields.single() as TableField<R, ID>,
    @Suppress("UNCHECKED_CAST")
    private val dbId: (MID) -> ID = { mid -> mid.id as ID },
    @Suppress("UNCHECKED_CAST")
    version: TableField<R, Long> = table.recordVersion as TableField<R, Long>,
    @Suppress("UNCHECKED_CAST")
    createdAt: TableField<R, Instant> = table.field("record_created_at") as TableField<R, Instant>,
    stripNotModifiedFields: Boolean = false,
    private val ownedModelSpecs: List<OwnedModelSpec<MID, A>> = listOf(),
    private val ownedEntitySpecs: List<OwnedEntitySpec<ID, MID, *, *, *>> = listOf(),
) : AbstractJooqRepository<ID, MID, A, AE, R>(
    queryExecutor, dslContext, table, tableId, dbId, version, createdAt, stripNotModifiedFields,
), ModelRepository<MID, A>
    where ID : Comparable<ID>,
          MID : ModelId<out Comparable<*>>,
          A : Aggregate<MID, AE>,
          AE : ModelEvent<MID>,
          R : BaseModelRecord<ID> {

    init {
        val entityClasses = ownedEntitySpecs.map { it.entityClass }
        check(entityClasses.size == entityClasses.toSet().size) {
            "${this::class.simpleName} lists two OwnedEntitySpecs for one entity class: an aggregate holds one " +
                "OwnedEntities per class, so list one spec per class"
        }
    }

    /**
     * Builds an aggregate. A read calls it twice for each record: first with an [Owned] that holds no models and
     * empty entities, to learn the aggregate's id, then with what was loaded for it. Pass `owned.entities()` for each
     * entity class to the aggregate: a read fails when the aggregate does not hold the holder [owned] gave it.
     */
    protected abstract fun fromRecord(
        record: R,
        modelState: PersistentState<MID, AE>,
        owned: Owned,
    ): A

    /**
     * Writes the root only, and returns it with its owned entities as if they were written: a unit of work writes them,
     * after this, from what the holders changed.
     */
    override suspend fun <ME : A> add(context: TransactionalContext, model: ME): ME {
        val record = persistRecord(context, model)
        return written(record, model)
    }

    override suspend fun <ME : A> add(context: TransactionalContext, models: List<ME>): List<ME> {
        val records = persistRecords(context, models)
        return records.mapIndexed { idx, record -> written(record, models[idx]) }
    }

    /**
     * Writes the root only, and returns it with its owned entities as if they were written: a unit of work writes them,
     * after this, from what the holders changed.
     */
    override suspend fun <ME : A> update(context: TransactionalContext, model: ME): ME {
        val record = updateRecord(context, model)
        return written(record, model)
    }

    override suspend fun <ME : A> update(context: TransactionalContext, models: List<ME>): List<ME> {
        val records = updateRecords(context, models)
        val modelByDbId = models.associateBy { dbId(it.id()) }
        return records.map { record -> written(record, modelByDbId.getValue(record.get(tableId)!!)) }
    }

    // Owned rows are not touched.
    override suspend fun <ME : A> touch(context: TransactionalContext, model: ME): ME {
        val record = touchRecord(model)
        return written(record, model)
    }

    override suspend fun find(id: MID): A? {
        val record = atMostOneRecord(dslContext.selectFrom(table).where(tableId.eq(dbId(id)))) ?: return null
        return gather(listOf(record)).single()
    }

    override suspend fun list(ids: Collection<MID>): List<A> {
        val uniqueIds = ids.toSet()
        if (uniqueIds.isEmpty()) return listOf()
        val records = allRecords(dslContext.selectFrom(table).where(anyOf(tableId, uniqueIds.map { dbId(it) })))
        if (records.isEmpty()) return listOf()
        return gather(records)
    }

    // The model as stored once written: its owned entities as written, so a later write of it changes none of them.
    private fun <ME : A> written(record: R, model: ME): ME {
        for (holder in model.ownedEntities()) {
            check(ownedEntitySpecs.any { it.entityClass == holder.entityClass }) {
                "${this::class.simpleName} writes aggregate [${model.id().stringValue()}], which holds " +
                    "${holder.entityClass.simpleName} entities no OwnedEntitySpec loads, so no read of it would " +
                    "succeed: list one in ownedEntitySpecs"
            }
        }
        val entities = model.ownedEntities().associate<_, KClass<*>, _> { it.entityClass to it.rebased() }
        val owned = Owned(model.ownedModels(), entities)
        @Suppress("UNCHECKED_CAST")
        return built(record, persistentState(record), owned) as ME
    }

    private fun built(record: R, modelState: PersistentState<MID, AE>, owned: Owned): A {
        val aggregate = fromRecord(record, modelState, owned)
        for (spec in ownedEntitySpecs) {
            val holder = owned.entitiesByClass[spec.entityClass]
            check(holder != null && aggregate.ownedEntities().any { it === holder }) {
                "${this::class.simpleName}.fromRecord built aggregate [${aggregate.id().stringValue()}] without " +
                    "the ${spec.entityClass.simpleName} entities its OwnedEntitySpec loads: pass " +
                    "owned.entities() to the aggregate"
            }
        }
        return aggregate
    }

    private suspend fun gather(records: List<R>): List<A> {
        val states = records.map(::persistentState)
        val noEntities = ownedEntitySpecs.associate<_, KClass<*>, _> { it.entityClass to it.loaded(listOf()) }
        val rootOnly = Owned(listOf(), noEntities)
        val rootModels = records.mapIndexed { idx, record -> fromRecord(record, states[idx], rootOnly) }
        val ownedByParent = mutableMapOf<MID, MutableList<Model<*, *>>>()
        for (spec in ownedModelSpecs) {
            val byParent = spec.loadForParents(rootModels)
            for ((parentId, models) in byParent) {
                ownedByParent.getOrPut(parentId) { mutableListOf() }.addAll(models)
            }
        }
        val parentIds = rootModels.map { it.id() }
        val holdersBySpec = ownedEntitySpecs.map { spec -> spec.entityClass to loadOwned(spec, parentIds) }
        return records.mapIndexed { idx, record ->
            val parentId = parentIds[idx]
            val entities = holdersBySpec.associate<_, KClass<*>, OwnedEntities<*, *>> { (entityClass, byOwner) ->
                entityClass to byOwner.getValue(parentId)
            }
            built(record, states[idx], Owned(ownedByParent[parentId] ?: listOf(), entities))
        }
    }

    // One select for every parent, run here, after the root select and with this repository's executor, so the
    // entities are read where the roots were. Nothing is cached: each read loads them again.
    private suspend fun <E : OwnedEntity<MID, K>, K : EntityKey<E>, ER : BaseEntityRecord> loadOwned(
        spec: OwnedEntitySpec<ID, MID, E, K, ER>,
        parentIds: List<MID>,
    ): Map<MID, OwnedEntities<E, K>> {
        val select = spec.repository.ownedSelect(anyOf(spec.ownedBy, parentIds.map(dbId)))
        val byOwner = allRecords(select).map(spec.repository::entityOf).groupBy { it.ownerId() }
        val foreign = byOwner.keys - parentIds.toSet()
        check(foreign.isEmpty()) {
            "${this::class.simpleName} loaded ${spec.entityClass.simpleName} entities owned by " +
                "${foreign.map { it.stringValue() }}, aggregates the read did not ask for: an OwnedEntitySpec's " +
                "ownedBy is the column that holds the owner's id"
        }
        return parentIds.associateWith { spec.loaded(byOwner[it] ?: listOf()) }
    }

    private fun <T> anyOf(field: Field<T>, values: List<T>): Condition = when {
        values.size <= 3 -> field.`in`(values)
        else -> field.eq(DSL.any(*values.map<T, Field<T>>(DSL::`val`).toTypedArray()))
    }
}
