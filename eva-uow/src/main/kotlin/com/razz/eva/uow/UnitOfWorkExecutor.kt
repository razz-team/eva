package com.razz.eva.uow

import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelEvent
import com.razz.eva.domain.Principal
import com.razz.eva.events.UowEvent
import com.razz.eva.persistence.ConnectionAcquisitionCounter
import com.razz.eva.persistence.ConnectionMode
import com.razz.eva.persistence.ConnectionMode.REQUIRE_EXISTING
import com.razz.eva.persistence.ConnectionMode.REQUIRE_NEW
import com.razz.eva.persistence.PersistenceException
import com.razz.eva.persistence.PersistenceException.UniqueModelRecordViolationException
import com.razz.eva.persistence.PersistenceException.UniqueUowEventRecordViolationException
import com.razz.eva.persistence.PrimaryConnectionRequiredFlag
import com.razz.eva.tracing.getEvaMeter
import com.razz.eva.tracing.getEvaTracer
import com.razz.eva.tracing.use
import com.razz.eva.uow.OtelAttributes.ATTEMPT
import com.razz.eva.uow.OtelAttributes.EVENT_NAME
import com.razz.eva.uow.OtelAttributes.EXCEPTION
import com.razz.eva.uow.OtelAttributes.MODEL_ID
import com.razz.eva.uow.OtelAttributes.MODEL_NAME
import com.razz.eva.uow.OtelAttributes.PRINCIPAL_ID
import com.razz.eva.uow.OtelAttributes.SPAN_PERFORM
import com.razz.eva.uow.OtelAttributes.SPAN_PERSIST
import com.razz.eva.uow.OtelAttributes.TABLE
import com.razz.eva.uow.OtelAttributes.UOW_ID
import com.razz.eva.uow.OtelAttributes.UOW_NAME
import com.razz.eva.uow.OtelAttributes.UOW_OPERATION
import com.razz.eva.uow.OtelAttributes.WILL_RETRY
import com.razz.eva.uow.UnitOfWorkExecutor.ClassToUow
import com.razz.eva.uow.guarded.ChainKeys
import com.razz.eva.uow.guarded.ChainSlot
import com.razz.eva.uow.guarded.ChainFailed
import com.razz.eva.uow.guarded.ChainStep
import com.razz.eva.uow.guarded.ChainWrite
import com.razz.eva.uow.guarded.Composed
import com.razz.eva.uow.guarded.Composing
import com.razz.eva.uow.guarded.GuardedUnitOfWork
import com.razz.eva.uow.guarded.Kept
import com.razz.eva.uow.guarded.Ran
import com.razz.eva.uow.guarded.RanUnit
import com.razz.eva.uow.guarded.SkipIdentity
import com.razz.eva.uow.guarded.checkChainConfiguration
import com.razz.eva.uow.guarded.checkChainResult
import com.razz.eva.uow.guarded.checkSameGuarding
import com.razz.eva.uow.guarded.checkVersions
import com.razz.eva.uow.guarded.locksOf
import com.razz.eva.uow.guarded.ownerOf
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.metrics.LongHistogram
import io.opentelemetry.api.trace.Span
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import mu.KotlinLogging
import java.time.Instant
import java.time.InstantSource
import kotlin.collections.flatMap
import kotlin.reflect.KClass

infix fun <PRINCIPAL, PARAMS, RESULT, UOW> KClass<UOW>.withFactory(
    factory: (ExecutionContext) -> UOW,
) where PRINCIPAL : Principal<*>,
      PARAMS : UowParams<PARAMS>,
      UOW : BaseUnitOfWork<PRINCIPAL, PARAMS, RESULT, *>,
      RESULT : Any =
    ClassToUow(this, factory)

class UnitOfWorkExecutor(
    factories: List<ClassToUow<*, *, *, *>>,
    private val persisting: Persisting,
    private val clock: InstantSource,
    private val openTelemetry: OpenTelemetry,
) {
    @ExecutionContextApi
    fun executionContext() = ExecutionContext(clock, openTelemetry)

    class ClassToUow<PRINCIPAL, PARAMS, RESULT, UOW> internal constructor(
        internal val uowClass: KClass<UOW>,
        internal val uowFactory: (ExecutionContext) -> UOW,
    ) where PRINCIPAL : Principal<*>,
          UOW : BaseUnitOfWork<PRINCIPAL, PARAMS, RESULT, *>,
          PARAMS : UowParams<PARAMS>,
          RESULT : Any

    private val logger = KotlinLogging.logger {}
    private val classToFactory = factories.groupBy(ClassToUow<*, *, *, *>::uowClass).mapValues {
        it.value.singleOrNull()?.uowFactory
            ?: throw IllegalArgumentException("Attempted to register multiple factories for ${it.key.simpleName}")
    }

    suspend fun <PRINCIPAL, PARAMS, RESULT, UOW> execute(
        principal: PRINCIPAL,
        uowFactory: (ExecutionContext) -> UOW,
        params: InstantiationContext.() -> PARAMS,
    ): RESULT where PRINCIPAL : Principal<*>,
          PARAMS : UowParams<PARAMS>,
          RESULT : Any,
          UOW : BaseUnitOfWork<PRINCIPAL, PARAMS, RESULT, *> {
        return execute(
            principal = principal,
            uowName = "<dynamic uow factory>",
            uowFactory = uowFactory,
            params = params,
        )
    }

    private suspend fun <PRINCIPAL, PARAMS, RESULT, UOW> execute(
        principal: PRINCIPAL,
        uowName: String,
        uowFactory: (ExecutionContext) -> UOW,
        params: InstantiationContext.() -> PARAMS,
    ): RESULT where PRINCIPAL : Principal<*>,
          PARAMS : UowParams<PARAMS>,
          RESULT : Any,
          UOW : BaseUnitOfWork<PRINCIPAL, PARAMS, RESULT, *> {
        val startTime = System.nanoTime()
        val uowSpan = uowSpan().apply {
            updateName(uowName)
            setAttribute(UOW_NAME, uowName)
        }
        var name = uowName
        try {
            var currentAttempt = 0
            val run = InstantiationContext.Run()
            while (true) {
                val now = clock.instant()
                val context = InstantiationContext.External(currentAttempt, principal, run)
                val executionContext = ExecutionContext(Clocks.fixedUTC(now), openTelemetry, attempt = context)
                val uow = uowFactory(executionContext)
                if (currentAttempt == 0) {
                    name = uow.name()
                    uowSpan.updateName(name)
                    uowSpan.setAttribute(UOW_NAME, name)
                }
                checkBuiltFor(uow, context)
                val constructedParams = withContext(PrimaryConnectionRequiredFlag) { params(context) }
                val attempted = attempt(uow, principal, constructedParams, now, name, uowSpan)
                val committed = when (attempted) {
                    is Attempted.Conflict -> {
                        val ex = attempted.ex
                        uowSpan.addEvent(
                            "persistence.exception",
                            Attributes.of(
                                SpanAttributes.peristenceException,
                                ex::class.simpleName ?: "Unknown",
                                SpanAttributes.modelIds,
                                (ex as? PersistenceException.ModelAware)?.modelIds?.map { it.stringValue() }
                                    ?: listOf(),
                            ),
                        )
                        val config = uow.configuration()
                        val willRetry = config.retry.shouldRetry(currentAttempt, ex)
                        incrementPersistenceExceptionMetric(ex, name, currentAttempt, willRetry)
                        if (willRetry) {
                            currentAttempt += 1
                            logger.warn(ex) {
                                "Retrying UnitOfWork: ${uow.name()}. Attempt: $currentAttempt"
                            }
                            continue
                        }
                        return uow.onFailure(constructedParams, ex)
                    }
                    is Attempted.Committed -> attempted
                }
                persisting.publish(committed.uowEvent)
                uowSpan.setAttribute(
                    UOW_ID,
                    committed.uowEvent.id.toString(),
                )
                return if (uow.configuration().returnRoundtrippedModels) {
                    result(committed.changes, committed.persisted)
                } else {
                    committed.changes.result
                }
            }
        } catch (ex: Exception) {
            uowSpan.recordException(ex)
            throw ex
        } finally {
            val endTime = System.nanoTime()
            val elapsedTime = endTime - startTime
            timer.record(elapsedTime, Attributes.of(AttributeKey.stringKey("uow.name"), name))
            uowSpan.end()
        }
    }

    /**
     * Starts a chain of guarded units of work that run under [principal] and are written in one transaction, each unit
     * with its own `uow_events` row, as [execute] writes it. The chain retries as a whole, with [retry]; the units' own
     * retries are not used. The chain's span and timers are named after its first unit.
     */
    fun <P : Principal<*>> compose(principal: P, retry: Retry?): Composing<P> =
        Composing(this, principal, retry, name = null, allOrNothing = false)

    /** As [compose], with the name the chain's span and timers carry. Each unit's row keeps its own unit's name. */
    fun <P : Principal<*>> compose(principal: P, retry: Retry?, name: String): Composing<P> =
        Composing(this, principal, retry, name, allOrNothing = false)

    // Runs the chain's attempts: performs every step, checks every result and version, persists once with a row per
    // unit, and publishes the rows.
    internal suspend fun <P : Principal<*>, R> execute(chain: Composed<P, R>, failed: ChainFailed?): R {
        val startTime = System.nanoTime()
        var name = chain.name ?: "<chain>"
        val uowSpan = uowSpan().apply {
            updateName(name)
            setAttribute(UOW_NAME, name)
        }
        // the units whose block the current attempt started, for [failed]
        var started = mutableListOf<RanUnit>()
        try {
            var currentAttempt = 0
            // only the retries the chain's retry granted: a fresh attempt after a dropped unit takes none
            var retries = 0
            val run = InstantiationContext.Run()
            // the units this run dropped, each with the result its onFailure returned
            val dropped = mutableMapOf<SkipIdentity, Any>()
            while (true) {
                started = mutableListOf()
                val now = clock.instant()
                val attempt = performChain(chain, currentAttempt, run, now, uowSpan, dropped, started) {
                    if (currentAttempt == 0 && chain.name == null) {
                        name = it
                        uowSpan.updateName(name)
                        uowSpan.setAttribute(UOW_NAME, name)
                    }
                }
                if (attempt.ran.isEmpty()) return chain.results(attempt.results { it.result })
                val write = ChainWrite(attempt.ran, name)
                uowSpan.setAttribute(MODEL_ID, write.final.modelChangesToPersist.map { it.id.stringValue() })
                uowSpan.setAttribute(PRINCIPAL_ID, chain.principal.id.toString())
                val (uowEvents, persisted) = try {
                    writeChain(write, chain.principal, now, name, uowSpan)
                } catch (ex: PersistenceException) {
                    val failure =
                        chainFailure(ex, chain, attempt, write, name, currentAttempt, retries, dropped, uowSpan)
                    when (failure) {
                        is ChainFailure.Again -> {
                            if (failure.retried) retries += 1
                            currentAttempt += 1
                            continue
                        }
                        is ChainFailure.Answered -> return chain.results(listOf(listOf(failure.result)))
                    }
                }
                write.rows.forEach { incrementEventsMetric(it.modelEvents, it.uowName) }
                uowEvents.forEach { persisting.publish(it) }
                // as execute does; a longer chain names each row on its unit's span
                if (chain.isOneUnit) uowSpan.setAttribute(UOW_ID, uowEvents.single().id.toString())
                return chain.results(
                    attempt.results { slot ->
                        when (slot) {
                            is Ran<*> -> result(slot.changes, write.final.modelChangesToPersist, persisted)
                            is Kept -> slot.result
                        }
                    },
                )
            }
        } catch (ex: Exception) {
            uowSpan.recordException(ex)
            if (failed != null) tellFailed(failed, started.toList(), ex)
            throw ex
        } finally {
            timer.record(System.nanoTime() - startTime, Attributes.of(AttributeKey.stringKey("uow.name"), name))
            uowSpan.end()
        }
    }

    // A listener's failure never replaces the chain's: it goes on [ex] as suppressed.
    private suspend fun tellFailed(failed: ChainFailed, units: List<RanUnit>, ex: Exception) {
        try {
            failed.ran(units, ex)
        } catch (listener: Exception) {
            if (listener !== ex) ex.addSuppressed(listener)
        }
    }

    /** One attempt of a chain: what each step's units left, one slot for each unit a step listed. */
    private class ChainAttempt<P : Principal<*>>(private val steps: List<List<ChainSlot>>) {
        val ran: List<Ran<P>> = steps.flatten().filterIsInstance<Ran<P>>()
        val listed: Int = steps.sumOf { it.size }

        fun results(of: (ChainSlot) -> Any?): List<List<Any?>> = steps.map { units -> units.map(of) }
    }

    private suspend fun writeChain(
        write: ChainWrite<*>,
        principal: Principal<*>,
        now: Instant,
        name: String,
        uowSpan: Span,
    ): Pair<List<UowEvent>, List<Model<*, *>>> {
        // a version conflict retries first: the result checks judge the state the retry reads
        checkVersions(write.final)
        write.ran.forEach { checkChainResult(it.uow.name(), it.changes, write.final) }
        return timed(persistTimer, name) {
            withContext(uowSpan.asContextElement()) {
                persistingSpan(name).use {
                    persisting.persist(
                        rows = write.rows,
                        principal = principal,
                        modelChanges = write.final.modelChangesToPersist,
                        entityChanges = write.final.entityChangesToPersist,
                        now = now,
                        persistOrder = write.order,
                        connectionMode = REQUIRE_NEW,
                    )
                }
            }
        }
    }

    /** What follows a chain's failed write: another attempt, or the answer of a one-unit chain's unit. */
    private sealed interface ChainFailure {
        class Again(val retried: Boolean) : ChainFailure
        class Answered(val result: Any) : ChainFailure
    }

    // The chain's retry first, as execute asks a unit's. Then the unit that owns the failure answers it from its
    // onFailure, and the chain runs again without it; a failure no unit owns is rethrown.
    private suspend fun <P : Principal<*>> chainFailure(
        ex: PersistenceException,
        chain: Composed<P, *>,
        attempt: ChainAttempt<P>,
        write: ChainWrite<P>,
        name: String,
        currentAttempt: Int,
        retries: Int,
        dropped: MutableMap<SkipIdentity, Any>,
        uowSpan: Span,
    ): ChainFailure {
        uowSpan.addEvent(
            "persistence.exception",
            Attributes.of(
                SpanAttributes.peristenceException,
                ex.javaClass.simpleName,
                SpanAttributes.modelIds,
                (ex as? PersistenceException.ModelAware)?.modelIds?.map { it.stringValue() } ?: listOf(),
            ),
        )
        if (chain.retry.shouldRetry(retries, ex)) {
            incrementPersistenceExceptionMetric(ex, name, currentAttempt, true)
            logger.warn(ex) { "Retrying chain: $name. Attempt: ${currentAttempt + 1}" }
            return ChainFailure.Again(retried = true)
        }
        val asked = when {
            chain.allOrNothing -> null
            // a one-unit chain's unit answers every failure, as execute's does
            chain.isOneUnit -> write.ran.single()
            else -> ownerOf(ex, write)?.takeIf { owner ->
                // each unit is dropped once, and a run drops no more units than the failed attempt listed
                owner.identity.let { it != null && it !in dropped && dropped.size < attempt.listed }
            }
        }
        // a duplicate counts under its unit only when that unit's onFailure answers it
        val duplicate = ex is UniqueUowEventRecordViolationException || ex is UniqueModelRecordViolationException
        val countedAs = asked?.uow?.name()?.takeIf { duplicate } ?: name
        incrementPersistenceExceptionMetric(ex, countedAs, currentAttempt, false)
        if (asked == null) throw ex
        val answer = withContext(PrimaryConnectionRequiredFlag) { asked.prepared.failed(ex) }
        if (chain.isOneUnit) return ChainFailure.Answered(answer)
        val skipped = checkNotNull(asked.identity) {
            "${asked.uow.label()} was asked without an identity to skip it by"
        }
        dropped[skipped] = answer
        logger.warn(ex) {
            "Chain $name runs again without ${asked.uow.label()}, answered by its onFailure. " +
                "Attempt: ${currentAttempt + 1}"
        }
        return ChainFailure.Again(retried = false)
    }

    // One attempt of a chain's units, step by step, each started from the changes of the last unit that ran, without
    // the write. A unit [dropped] names is not run: its kept result takes its place. [started] gets each unit as its
    // block starts. [named] gets the first unit's name once it is built.
    private suspend fun <P : Principal<*>> performChain(
        chain: Composed<P, *>,
        attempt: Int,
        run: InstantiationContext.Run,
        now: Instant,
        uowSpan: Span,
        dropped: Map<SkipIdentity, Any>,
        started: MutableList<RanUnit>,
        named: (String) -> Unit,
    ): ChainAttempt<P> {
        val steps = mutableListOf<List<ChainSlot>>()
        var last: Ran<P>? = null
        val keys = ChainKeys()
        for ((index, step) in chain.steps.withIndex()) {
            // what the steps before returned: their params lambdas get it, as values to decide on
            val earlier = chain.nested(steps.map { units -> units.map { it.result } })
            val units = step.units(earlier)
            // a then step keeps its place in every attempt; a thenEach item does not
            val place = SkipIdentity.Step(index).takeIf { step is ChainStep.One }
            steps += units.map { unit ->
                if (place != null && place in dropped) return@map Kept(dropped.getValue(place))
                val context = InstantiationContext.External(attempt, chain.principal, run)
                // a later unit starts from the earlier units' changes, the guarded models they changed locked; the
                // first from an empty block's, so it records the versions the later units compare with
                val before = last
                val handOff = if (before == null) {
                    ChangesAccumulator().handOffToNextUnit(mapOf())
                } else {
                    checkNotNull(before.changes.accumulator)
                        .handOffToNextUnit(locksOf(before.changes, before.uow.guarding()))
                }
                val executionContext = ExecutionContext(Clocks.fixedUTC(now), openTelemetry, handOff, context)
                val prepared = unit.prepare(executionContext, context, earlier) { uow ->
                    if (last == null) named(uow.name())
                    checkBuiltFor(uow, context)
                    checkSameGuarding(uow, last?.uow)
                    checkChainConfiguration(uow)
                }
                val unitName = prepared.uow.name()
                val keyed = prepared.idempotencyKey?.let { key ->
                    keys.admit(prepared.uow, key)
                    SkipIdentity.Keyed(unitName, key)
                }
                if (keyed != null && keyed in dropped) return@map Kept(dropped.getValue(keyed))
                val rowId = UowEvent.Id.random()
                started += RanUnit(unitName, prepared.params)
                val changes = instrumentedPerform(unitName) { acquisitions ->
                    withContext(PrimaryConnectionRequiredFlag + acquisitions + uowSpan.asContextElement()) {
                        performingSpan(unitName)
                            .apply { if (!chain.isOneUnit) setAttribute(UOW_ID, rowId.toString()) }
                            .use { prepared.perform(chain.principal) }
                    }
                }
                checkOutcome(prepared.uow, changes, unitName)
                Ran(prepared, rowId, changes, keyed ?: place).also { last = it }
            }
        }
        return ChainAttempt(steps)
    }

    private sealed interface Attempted<out RESULT : Any> {

        class Committed<RESULT : Any>(
            val changes: Changes<RESULT>,
            val uowEvent: UowEvent,
            val persisted: List<Model<*, *>>,
        ) : Attempted<RESULT>

        class Conflict(val ex: PersistenceException) : Attempted<Nothing>
    }

    private suspend fun <PRINCIPAL, PARAMS, RESULT, UOW> attempt(
        uow: UOW,
        principal: PRINCIPAL,
        params: PARAMS,
        now: Instant,
        name: String,
        uowSpan: Span,
    ): Attempted<RESULT> where PRINCIPAL : Principal<*>,
          PARAMS : UowParams<PARAMS>,
          RESULT : Any,
          UOW : BaseUnitOfWork<PRINCIPAL, PARAMS, RESULT, *> {
        return when (uow.configuration().writeTxScope) {
            WriteTxScope.FLUSH -> {
                // tryPerform stays outside the conflict handling: its persistence exceptions
                // propagate raw instead of routing to retry/onFailure
                val changes = performAttempt(
                    uow = uow,
                    principal = principal,
                    params = params,
                    name = name,
                    uowSpan = uowSpan,
                )
                try {
                    persistAttempt(
                        uow = uow,
                        principal = principal,
                        params = params,
                        changes = changes,
                        now = now,
                        name = name,
                        uowSpan = uowSpan,
                        connectionMode = REQUIRE_NEW,
                    )
                } catch (ex: PersistenceException) {
                    Attempted.Conflict(ex)
                }
            }
            WriteTxScope.FULL_UOW -> try {
                persisting.transactionally {
                    val changes = performAttempt(
                        uow = uow,
                        principal = principal,
                        params = params,
                        name = name,
                        uowSpan = uowSpan,
                    )
                    persistAttempt(
                        uow = uow,
                        principal = principal,
                        params = params,
                        changes = changes,
                        now = now,
                        name = name,
                        uowSpan = uowSpan,
                        connectionMode = REQUIRE_EXISTING,
                    )
                }
            } catch (ex: PersistenceException) {
                Attempted.Conflict(ex)
            }
        }
    }

    private suspend fun <PRINCIPAL, PARAMS, RESULT, UOW> performAttempt(
        uow: UOW,
        principal: PRINCIPAL,
        params: PARAMS,
        name: String,
        uowSpan: Span,
    ): Changes<RESULT> where PRINCIPAL : Principal<*>,
          PARAMS : UowParams<PARAMS>,
          RESULT : Any,
          UOW : BaseUnitOfWork<PRINCIPAL, PARAMS, RESULT, *> {
        val changes = instrumentedPerform(name) { acquisitions ->
            withContext(PrimaryConnectionRequiredFlag + acquisitions + uowSpan.asContextElement()) {
                performingSpan(name).use {
                    uow.tryPerform(principal, params)
                }
            }
        }
        checkOutcome(uow, changes, name)
        uowSpan.setAttribute(
            MODEL_ID,
            changes.modelChangesToPersist.map { it.id.stringValue() },
        )
        uowSpan.setAttribute(
            PRINCIPAL_ID,
            principal.id.toString(),
        )
        incrementEventsMetric(changes.modelChangesToPersist.flatMap { it.modelEvents }, name)
        return changes
    }

    private suspend fun <PRINCIPAL, PARAMS, RESULT, UOW> persistAttempt(
        uow: UOW,
        principal: PRINCIPAL,
        params: PARAMS,
        changes: Changes<RESULT>,
        now: Instant,
        name: String,
        uowSpan: Span,
        connectionMode: ConnectionMode,
    ): Attempted.Committed<RESULT> where PRINCIPAL : Principal<*>,
          PARAMS : UowParams<PARAMS>,
          RESULT : Any,
          UOW : BaseUnitOfWork<PRINCIPAL, PARAMS, RESULT, *> {
        val (uowEvent, persisted) = timed(persistTimer, name) {
            withContext(uowSpan.asContextElement()) {
                persistingSpan(name).use {
                    persisting.persist(
                        uowName = uow.name(),
                        params = params,
                        principal = principal,
                        modelChanges = changes.modelChangesToPersist,
                        entityChanges = changes.entityChangesToPersist,
                        now = now,
                        persistOrder = changes.persistOrder,
                        connectionMode = connectionMode,
                    )
                }
            }
        }
        return Attempted.Committed(changes, uowEvent, persisted)
    }

    private fun <RESULT> result(
        changes: Changes<RESULT>,
        persisted: List<Model<*, *>>,
    ): RESULT = result(changes, changes.modelChangesToPersist, persisted)

    // A chain's unit resolves its result against the chain's changes, which hold every unit's.
    private fun <RESULT> result(
        changes: Changes<RESULT>,
        modelChanges: List<ModelChange>,
        persisted: List<Model<*, *>>,
    ): RESULT {
        // roundtrip { } builder rebuilds the result from persisted models; otherwise default-roundtrip the result.
        val builder = changes.resultBuilder
        if (builder != null) {
            val byId = persisted.associateBy { it.id() }
            @Suppress("UNCHECKED_CAST")
            return builder(PersistedLookup { byId[it] }) as RESULT
        }
        return roundtrippedResult(changes.result, modelChanges, persisted)
    }

    private fun <RESULT> roundtrippedResult(
        result: RESULT,
        modelChanges: List<ModelChange>,
        persisted: List<Model<*, *>>,
    ) = when (result) {
        is Model<*, *> -> {
            // don't try to find persisted data for returned values such as `notChanged(model)`
            if (modelChanges.any { it !is NoopModel && it.id == result.id() }) {
                @Suppress("UNCHECKED_CAST")
                val roundtripped = persisted.singleOrNull { it.id() == result.id() } as? RESULT
                if (roundtripped == null) logger.warn {
                    "Unable to find returned model [${result.id().stringValue()}] in persisted changes"
                }
                roundtripped ?: result
            } else result
        }
        is Collection<*> -> {
            val models = result.filterIsInstance<Model<*, *>>()
            if (models.isEmpty()) result
            else {
                val toPersist = modelChanges
                    .mapNotNull { if (it is NoopModel) null else it.id }.toSet()
                // don't try to find persisted data for returned values such as `notChanged(model)`
                val persistedById = persisted.associateBy { it.id() }
                val matched = models.mapNotNull { model ->
                    if (toPersist.contains(model.id())) {
                        persistedById[model.id()]
                    } else model
                }
                @Suppress("UNCHECKED_CAST")
                if (matched.size == models.size) matched as RESULT
                else {
                    val notFound = models.filter { !matched.contains(it) }.joinToString { it.id().stringValue() }
                    logger.warn { "Unable to find returned models in persisted changes: $notFound" }
                    result
                }
            }
        }
        else -> result
    }

    suspend fun <PRINCIPAL, PARAMS, RESULT, UOW> execute(
        target: KClass<UOW>,
        principal: PRINCIPAL,
        params: InstantiationContext.() -> PARAMS,
    ): RESULT where PRINCIPAL : Principal<*>,
          PARAMS : UowParams<PARAMS>,
          RESULT : Any,
          UOW : BaseUnitOfWork<PRINCIPAL, PARAMS, RESULT, *> {
        return execute(
            principal = principal,
            uowName = target.java.simpleName,
            uowFactory = { exCtx -> create(exCtx, target) },
            params = params,
        )
    }

    private suspend fun Retry?.shouldRetry(currentAttempt: Int, ex: PersistenceException): Boolean =
        this?.getNextDelay(currentAttempt, ex)?.let {
            delay(it.toMillis())
            true
        } ?: false

    @Suppress("UNCHECKED_CAST", "UnreachableCode")
    private fun <PRINCIPAL, PARAMS, RESULT, UOW> create(
        executionContext: ExecutionContext,
        target: KClass<UOW>,
    ): UOW where PRINCIPAL : Principal<*>,
          PARAMS : UowParams<PARAMS>,
          RESULT : Any,
          UOW : BaseUnitOfWork<PRINCIPAL, PARAMS, RESULT, *> {
        val factory = classToFactory[target] ?: throw UowFactoryNotFoundException(target)
        return (factory as (ExecutionContext) -> UOW)(executionContext)
    }

    private fun incrementEventsMetric(modelEvents: List<ModelEvent<*>>, uowName: String) {
        modelEvents
            .forEach { modelEvent ->
                eventsMetric.add(
                    1,
                    Attributes.of(
                        AttributeKey.stringKey(MODEL_NAME), modelEvent.modelName,
                        AttributeKey.stringKey(EVENT_NAME), modelEvent.eventName(),
                        AttributeKey.stringKey(UOW_NAME), uowName,
                    ),
                )
            }
    }

    private val eventsMetric = openTelemetry.getEvaMeter()
        .counterBuilder("model.event")
        .setDescription("Number of model events emitted")
        .setUnit("count")
        .build()

    private fun incrementPersistenceExceptionMetric(
        ex: PersistenceException,
        uowName: String,
        attempt: Int,
        willRetry: Boolean,
    ) {
        runCatching {
            persistenceExceptionMetric.add(
                1,
                Attributes.of(
                    AttributeKey.stringKey(UOW_NAME), uowName,
                    AttributeKey.stringKey(EXCEPTION), ex::class.simpleName ?: "Unknown",
                    AttributeKey.stringKey(TABLE), tableName(ex),
                    AttributeKey.longKey(ATTEMPT), attempt.toLong(),
                    AttributeKey.booleanKey(WILL_RETRY), willRetry,
                ),
            )
        }
    }

    private fun tableName(ex: PersistenceException): String =
        (ex as? PersistenceException.TableAware)?.tableName ?: "unknown"

    private val persistenceExceptionMetric = openTelemetry.getEvaMeter()
        .counterBuilder("uow.persistence_exception")
        .setDescription("Number of persistence exceptions caught during UnitOfWork execution")
        .setUnit("count")
        .build()

    private fun uowSpan() = openTelemetry.getEvaTracer()
        .spanBuilder("Uow")
        .startSpan()

    private fun performingSpan(name: String) = openTelemetry.getEvaTracer()
        .spanBuilder("$name-$SPAN_PERFORM")
        .setAttribute(UOW_OPERATION, SPAN_PERFORM)
        .setAttribute(UOW_NAME, name)
        .startSpan()

    private fun persistingSpan(name: String) = openTelemetry.getEvaTracer()
        .spanBuilder("$name-$SPAN_PERSIST")
        .setAttribute(UOW_OPERATION, SPAN_PERSIST)
        .setAttribute(UOW_NAME, name)
        .startSpan()

    private val timer = createTimer("uow.timer", "Unit of work execution time")

    private val performTimer = createTimer("uow.perform.timer", "Unit of work perform phase execution time")

    private val persistTimer = createTimer("uow.persist.timer", "Unit of work persist phase execution time")

    // unit stays a curly-brace annotation so the prometheus exporter does not suffix the metric name
    private val performAcquisitionsMetric = openTelemetry.getEvaMeter()
        .histogramBuilder("uow.perform.connection.acquisitions")
        .setDescription("Pooled connection acquisitions during unit of work perform phase")
        .setUnit("{acquisition}")
        .ofLongs()
        .setExplicitBucketBoundariesAdvice(ACQUISITION_BUCKET_BOUNDARIES)
        .build()

    private fun createTimer(name: String, description: String) = openTelemetry.getEvaMeter()
        .histogramBuilder(name)
        .setDescription(description)
        .setUnit("ns")
        .ofLongs()
        // otel default boundaries are millisecond-oriented (5 .. 10000), so every nanosecond-scale
        // observation lands in +Inf and quantiles saturate; advise boundaries covering 0.5ms .. 60s
        .setExplicitBucketBoundariesAdvice(TIMER_BUCKET_BOUNDARIES_NANOS)
        .build()

    private inline fun <T> instrumentedPerform(uowName: String, block: (ConnectionAcquisitionCounter) -> T): T {
        val acquisitions = ConnectionAcquisitionCounter()
        val start = System.nanoTime()
        return try {
            block(acquisitions)
        } finally {
            val attributes = Attributes.of(AttributeKey.stringKey(UOW_NAME), uowName)
            performTimer.record(System.nanoTime() - start, attributes)
            performAcquisitionsMetric.record(acquisitions.count(), attributes)
        }
    }

    private inline fun <T> timed(timer: LongHistogram, uowName: String, block: () -> T): T {
        val start = System.nanoTime()
        return try {
            block()
        } finally {
            timer.record(System.nanoTime() - start, Attributes.of(AttributeKey.stringKey(UOW_NAME), uowName))
        }
    }

    private object SpanAttributes {

        val peristenceException = AttributeKey.stringKey("com.razz.eva.persistence.PersistenceException")
        val modelIds = AttributeKey.stringArrayKey("com.razz.eva.domain.ModelId")
    }

    companion object {
        private val TIMER_BUCKET_BOUNDARIES_NANOS = listOf(
            500_000L, // 0.5ms
            1_000_000L, // 1ms
            2_500_000L,
            5_000_000L,
            10_000_000L, // 10ms
            25_000_000L,
            50_000_000L,
            75_000_000L,
            100_000_000L, // 100ms
            250_000_000L,
            500_000_000L,
            1_000_000_000L, // 1s
            2_500_000_000L,
            5_000_000_000L,
            10_000_000_000L, // 10s
            30_000_000_000L,
            60_000_000_000L, // 60s
        )
        private val ACQUISITION_BUCKET_BOUNDARIES = listOf(0L, 1L, 2L, 3L, 5L, 8L, 13L, 21L, 50L)
    }
}

/**
 * What the executor demands of a unit of work its factory built for [context], before the params lambda runs. A
 * guarded unit of work reads its attempt from the ExecutionContext it holds. One built with a context kept from
 * another attempt or run would read the proofs of that attempt. No other unit of work reads the attempt, so the check
 * leaves them alone.
 */
internal fun checkBuiltFor(uow: BaseUnitOfWork<*, *, *, *>, context: InstantiationContext) {
    if (uow is GuardedUnitOfWork<*, *, *, *>) {
        check(uow.executionContext().attempt === context) {
            "${uow.name().ifEmpty { "A guarded unit of work" }} was built with an ExecutionContext other than the " +
                "one its factory received. Build the unit of work in the factory, with the ExecutionContext the " +
                "factory receives"
        }
    }
}

/**
 * What the executor demands of the changes a unit of work it runs returned, before it writes them. A spec that runs
 * an attempt applies the same checks, so it cannot pass on changes the executor refuses.
 */
internal fun checkOutcome(uow: BaseUnitOfWork<*, *, *, *>, changes: Changes<*>, name: String) {
    check(changes.accumulator != null) {
        "$name returned stubChanges; it builds test doubles only, a real UnitOfWork must go through changes { }"
    }
    checkBuiltBy(uow, changes, name)
    // over the merged set, so a plain family's child may hand a model back for its parent to register
    verifyResultAccounted(changes.result, changes.modelChangesToPersist)
    verifyResultInstances(changes.result, changes.modelChangesToPersist)
}
