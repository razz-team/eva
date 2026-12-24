package com.razz.eva.events

import com.razz.eva.domain.ModelEvent
import com.razz.eva.domain.ModelWithPrincipalEvent
import com.razz.eva.domain.VersionedEvent
import com.razz.eva.domain.Wire
import com.razz.eva.events.IntegrationModelEvent.EventName
import com.razz.eva.events.IntegrationModelEvent.ModelName
import com.razz.eva.events.JsonShapes.Companion.quoted
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.serializerOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KClass
import kotlin.reflect.full.allSuperclasses
import kotlin.reflect.full.declaredMemberFunctions

/**
 * How a service writes and reads its [versioned events][VersionedEvent]. The settings of the JSON are eva's, because
 * nearly all of them can change it. The service brings the serializers for the types it marks `@Contextual`, usually
 * the module of its own `Json`.
 *
 * A service has one format, for `Persisting` and for its consumers: no version shows that a serializer has the name of
 * another one and writes something else.
 */
@OptIn(ExperimentalSerializationApi::class)
class EventFormat(serializersModule: SerializersModule) {

    private val json = Json {
        this.serializersModule = serializersModule
        // an event keeps the default it was written with, also when that default changes
        encodeDefaults = true
        ignoreUnknownKeys = true
        allowStructuredMapKeys = true
    }
    private val shapes = JsonShapes(serializersModule)
    private val types = ConcurrentHashMap<KClass<*>, EventType<*>>()

    inline fun <reified E : VersionedEvent<*>> modelName(): ModelName = modelName(E::class)

    inline fun <reified E : VersionedEvent<*>> eventName(): EventName = eventName(E::class)

    /**
     * Fails, and says everything there is to fix, unless all versioned events among [events] can be published. A sealed
     * type stands for the events below it. `Persisting` calls this for the events of its models when it is built.
     */
    fun check(events: Collection<KClass<out ModelEvent<*>>>) {
        val versioned = versionedAmong(events)
        val problems = versioned.mapNotNull { event ->
            try {
                typeOf(event)
                null
            } catch (ex: UnfitEventException) {
                ex.message
            }
        }
        val namesakes = versioned.groupBy { it.wireName() }.filterValues { it.size > 1 }.map { (name, classes) ->
            "$name: more than one class has this name, ${classes.joinToString(" and ") { it.java.name }}"
        }
        check(problems.isEmpty() && namesakes.isEmpty()) {
            (problems + namesakes).joinToString("\n", prefix = "These events cannot be published:\n")
        }
    }

    @PublishedApi
    internal fun modelName(event: KClass<out VersionedEvent<*>>): ModelName = typeOf(event).modelName

    @PublishedApi
    internal fun eventName(event: KClass<out VersionedEvent<*>>): EventName = typeOf(event).eventName

    @PublishedApi
    internal fun <E : VersionedEvent<*>> read(event: IntegrationModelEvent, type: KClass<E>): E? {
        @Suppress("UNCHECKED_CAST")
        return typeOf(type).read(event) as E?
    }

    internal fun write(event: VersionedEvent<*>): Pair<JsonObject, EventVersion> {
        val type = typeOf(event::class)
        return type.write(event) to type.version
    }

    private fun typeOf(event: KClass<*>): EventType<VersionedEvent<*>> {
        @Suppress("UNCHECKED_CAST")
        return types.getOrPut(event) {
            try {
                newType(event)
            } catch (ex: UnfitEventException) {
                throw UnfitEventException("${event.wireName()}: ${ex.message}")
            }
        } as EventType<VersionedEvent<*>>
    }

    private fun newType(event: KClass<*>): EventType<*> {
        val wire = event.java.getAnnotation(Wire::class.java) ?: refuse("it is a VersionedEvent without @Wire")
        if (!event.isVersioned()) refuse(WIRE_ONLY)
        refuseOwnFunctions(event)
        event.hiddenProperty()?.let { hidden ->
            refuse("$hidden, and a reader would take its default for the value: only a getter can stay out of the JSON")
        }
        @Suppress("UNCHECKED_CAST")
        val serializer = serializerOrNull(event.java) as KSerializer<VersionedEvent<*>>?
            ?: refuse("it has no serializer: it is generic, or its module is built without the serialization plugin")
        val pins = Pins(wire.pins.asList())
        val shape = "${quoted(wire.model)}.${quoted(event.java.simpleName)}${shapeOf(event, serializer.descriptor)}"
        pins.objection(shape)?.let { refuse(it) }
        return EventType(ModelName(wire.model), EventName(event.java.simpleName), pins, serializer, json, shapes)
    }

    private fun refuseOwnFunctions(event: KClass<*>) {
        val parents = event.allSuperclasses - ModelEvent::class - VersionedEvent::class
        if ((parents + event).any { it.declares("eventName") }) {
            refuse("it has an eventName() of its own, and readers find it by the name of its class")
        }
        // below a parent that has one, Kotlin demands an override
        if (event.declares("integrationEvent") && parents.none { it.declares("integrationEvent") }) {
            refuse("it still has an integrationEvent(), which is not what is published: delete it")
        }
    }

    private fun shapeOf(event: KClass<*>, own: SerialDescriptor): String {
        if (own.isInline || own.kind != StructureKind.CLASS) refuse("it is not written as a JSON object")
        if (!ModelWithPrincipalEvent::class.java.isAssignableFrom(event.java)) return shapes.shapeOf(own)
        val principal = PrincipalPart.serializer().descriptor
        val taken = shapes.namesOf(principal).intersect(shapes.namesOf(own))
        if (taken.isNotEmpty()) refuse("$taken is where the principal's own fields go")
        return "${shapes.shapeOf(principal)}+${shapes.shapeOf(own)}"
    }

    private fun refuse(why: String): Nothing = throw UnfitEventException(why)

    override fun toString(): String = "EventFormat"

    companion object {

        private const val WIRE_ONLY = "it has @Wire and is no VersionedEvent, so it would lose its version"

        /** For a service without a format. */
        internal fun checkNoneIsVersioned(events: Collection<KClass<out ModelEvent<*>>>) {
            val versioned = versionedAmong(events)
            check(versioned.isEmpty()) {
                "Persisting needs the EventFormat of the service for ${versioned.joinToString { it.wireName() }}"
            }
        }

        internal fun checkNotVersioned(event: ModelEvent<*>) {
            check(!event::class.isWire()) { "${event::class.wireName()}: $WIRE_ONLY" }
        }

        private fun versionedAmong(events: Collection<KClass<out ModelEvent<*>>>): List<KClass<*>> =
            events.flatMap { it.concrete() }.distinct().filter { it.isWire() || it.isVersioned() }
    }
}

private fun KClass<*>.isWire(): Boolean = java.isAnnotationPresent(Wire::class.java)

private fun KClass<*>.isVersioned(): Boolean = VersionedEvent::class.java.isAssignableFrom(java)

private fun KClass<*>.declares(function: String): Boolean = declaredMemberFunctions.any { it.name == function }

private fun KClass<*>.concrete(): List<KClass<*>> = when {
    isSealed -> sealedSubclasses.flatMap { it.concrete() }
    // nobody can raise it, and nothing leads to the classes below it
    isAbstract -> listOf()
    else -> listOf(this)
}

private fun KClass<*>.wireName(): String =
    java.getAnnotation(Wire::class.java)?.let { "${it.model}.${java.simpleName}" } ?: java.name
