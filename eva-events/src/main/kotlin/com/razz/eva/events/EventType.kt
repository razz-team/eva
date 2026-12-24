package com.razz.eva.events

import com.razz.eva.domain.VersionedEvent
import com.razz.eva.events.IntegrationModelEvent.EventName
import com.razz.eva.events.IntegrationModelEvent.ModelName
import com.razz.eva.events.UnreadableEventException.IncompleteException
import com.razz.eva.events.UnreadableEventException.MalformedException
import com.razz.eva.events.UnreadableEventException.NotVersionedException
import com.razz.eva.events.UnreadableEventException.RepinnedException
import com.razz.eva.events.UnreadableEventException.TooNewException
import com.razz.eva.events.UnreadableEventException.TooOldException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** A versioned event's class whose last pin says what its JSON looks like. Only [EventFormat] makes one. */
internal class EventType<E : VersionedEvent<*>>(
    val modelName: ModelName,
    val eventName: EventName,
    private val pins: Pins,
    private val serializer: KSerializer<E>,
    private val json: Json,
    private val shapes: JsonShapes,
) {
    val version: EventVersion = pins.version()

    fun write(event: E): JsonObject {
        check(event.modelName == modelName.toString() && event.eventName() == eventName.toString()) {
            "$modelName.$eventName calls itself ${event.modelName}.${event.eventName()}: its readers would not find it"
        }
        return json.encodeToJsonElement(serializer, event).jsonObject
    }

    fun read(event: IntegrationModelEvent): E? {
        if (event.modelName != modelName || event.eventName != eventName) return null
        val name = "$modelName.$eventName [${event.id}]"
        val written = event.version ?: throw NotVersionedException(name)
        // A pin covers all the pins before it, so one that both sides have says that they agree up to there.
        val known = pins.versionOf(written.pins.last())
        when {
            known != null && known < pins.readsSince -> throw TooOldException(name, written, pins.readsSince)
            known != null && known < version.number -> Unit
            written.readableSince > version.number -> throw TooNewException(name, written, version.number)
            version.pins.last() !in written.pins -> throw RepinnedException(name, written, version.number)
            // Only an older event may lack a field: in this one the default would pass for the value.
            else -> shapes.absentField(serializer.descriptor, event.payload)?.let { missing ->
                throw IncompleteException(name, written, missing)
            }
        }
        return try {
            json.decodeFromJsonElement(serializer, event.payload)
        } catch (ex: Exception) {
            throw MalformedException(name, written, version.number, ex)
        }
    }
}
