package com.razz.eva.events

import com.razz.eva.serialization.json.SensitiveSerializer
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SealedSerializationApi
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.capturedKClass
import kotlinx.serialization.descriptors.nonNullOriginal
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.serializerOrNull

/**
 * Says in text what a type looks like in JSON: all that its descriptor knows and that changes what is written or how it
 * is read. The pins are made from this text, so it may never change for a type that did not. A type that could not be
 * read back as it was written has no text: it is refused.
 */
@OptIn(ExperimentalSerializationApi::class, SealedSerializationApi::class)
internal class JsonShapes(private val module: SerializersModule) {

    fun shapeOf(type: SerialDescriptor): String = value(type, "", listOf())

    /** The names under which the fields of [type] are found, aliases included. */
    fun namesOf(type: SerialDescriptor): Set<String> = (0 until type.elementsCount).flatMapTo(mutableSetOf()) { index ->
        type.namesOf(index)
    }

    /**
     * The first field of [type] that [json] does not have. A class is written with all its fields, so one that is
     * missing is not in the class that its writer had.
     */
    fun absentField(type: SerialDescriptor, json: JsonElement): String? = absentField(type, json, "")

    private fun absentField(type: SerialDescriptor, json: JsonElement, at: String): String? {
        val resolved = resolved(type.nonNullOriginal, at).nonNullOriginal
        return when {
            resolved.isInline -> absentField(resolved.getElementDescriptor(0), json, at)
            json is JsonArray -> absentInArray(resolved, json, at)
            json is JsonObject -> absentInObject(resolved, json, at)
            else -> null
        }
    }

    private fun absentInArray(type: SerialDescriptor, json: JsonArray, at: String): String? = when (type.kind) {
        StructureKind.LIST -> json.firstNotNullOfOrNull { absentField(type.getElementDescriptor(0), it, itemOf(at)) }
        // a map whose keys are objects is an array of its keys and values in turn
        StructureKind.MAP -> json.withIndex().firstNotNullOfOrNull { (index, part) ->
            absentField(type.getElementDescriptor(index % 2), part, itemOf(at))
        }
        else -> null
    }

    private fun absentInObject(type: SerialDescriptor, json: JsonObject, at: String): String? = when {
        type.kind == StructureKind.MAP ->
            json.values.firstNotNullOfOrNull { absentField(type.getElementDescriptor(1), it, itemOf(at)) }
        type.kind == PolymorphicKind.SEALED -> {
            val case = (json[discriminatorOf(type)] as? JsonPrimitive)?.content
            val cases = type.getElementDescriptor(1)
            (0 until cases.elementsCount).firstOrNull { cases.getElementName(it) == case }
                ?.let { absentField(cases.getElementDescriptor(it), json, at) }
        }
        type.kind == StructureKind.CLASS -> (0 until type.elementsCount).firstNotNullOfOrNull { index ->
            val field = inside(at, type.getElementName(index))
            when (val name = type.namesOf(index).firstOrNull { it in json }) {
                // only the compiler's serializers are known to write every field
                null -> field.takeIf { type.isCompiled() }
                else -> absentField(type.getElementDescriptor(index), json.getValue(name), field)
            }
        }
        else -> null
    }

    private fun value(type: SerialDescriptor, at: String, around: List<SerialDescriptor>): String {
        val resolved = resolved(type.nonNullOriginal, at)
        val shape = contents(resolved.nonNullOriginal, at, around)
        if (!type.isNullable && !resolved.isNullable) return shape
        val nullTwice = type.isNullable && resolved.isNullable
        if (nullTwice || shape.startsWith(NULLABLE) || shape in MAY_BE_NULL) {
            refuse(at, "is nullable around something that can be null itself, and a reader cannot tell the two apart")
        }
        return NULLABLE + shape
    }

    private fun resolved(type: SerialDescriptor, at: String): SerialDescriptor {
        if (type.kind != SerialKind.CONTEXTUAL) return type
        val contextual = type.capturedKClass ?: refuse(at, "has a serializer that does not say what it writes")
        if (contextual.java.typeParameters.isNotEmpty()) refuse(at, "is a generic @Contextual type")
        val serializer = module.getContextual(contextual) ?: serializerOrNull(contextual.java)
            ?: refuse(at, "has no serializer: EventFormat has none for ${contextual.simpleName}")
        return serializer.descriptor
    }

    private fun contents(type: SerialDescriptor, at: String, around: List<SerialDescriptor>): String {
        val builtIn = BUILT_IN[type.serialName]
        val outer = around.indexOfLast { it.isSameTypeAs(type) }
        return when {
            builtIn != null -> builtIn
            type.serialName == SensitiveSerializer.descriptor.serialName ->
                refuse(at, "is masked, so nobody can read it")
            type.isInline -> value(type.getElementDescriptor(0), at, around)
            outer >= 0 -> "^${around.size - outer}"
            around.size == DEEPEST ->
                refuse(at, "is nested $DEEPEST types deep, or is a generic type that contains itself")
            else -> structure(type, at, around)
        }
    }

    private fun structure(type: SerialDescriptor, at: String, around: List<SerialDescriptor>): String =
        when (val kind = type.kind) {
            is PrimitiveKind -> "${quoted(type.serialName)}(${wordFor(kind)})"
            SerialKind.ENUM -> type.elements { index -> namesOf(index).joinToString("/") { quoted(it) } }
                .joinToString("|", "enum(", ")")
            StructureKind.LIST -> "${collection(type)}<${value(type.getElementDescriptor(0), itemOf(at), around)}>"
            StructureKind.MAP -> "${collection(type)}<${key(type, at, around)},${element(type, at, around)}>"
            StructureKind.CLASS -> ownName(type) + fields(type, at, around + type)
            StructureKind.OBJECT -> "{}"
            PolymorphicKind.SEALED -> cases(type, at, around + type)
            PolymorphicKind.OPEN ->
                refuse(at, "is an open polymorphic type, and a reader cannot know every class of it")
            SerialKind.CONTEXTUAL -> refuse(at, "has a serializer that does not say what it writes")
        }

    private fun fields(type: SerialDescriptor, at: String, around: List<SerialDescriptor>): String {
        val fields = type.elements { index ->
            val names = namesOf(index).joinToString("/") { quoted(it) }
            val default = if (isElementOptional(index)) "=" else ""
            "$names$default:${value(getElementDescriptor(index), inside(at, getElementName(index)), around)}"
        }
        return fields.joinToString(";", "{", "}")
    }

    private fun cases(type: SerialDescriptor, at: String, around: List<SerialDescriptor>): String {
        if (type.elementsCount != 2) {
            refuse(at, "has a hand-written polymorphic serializer that does not list its cases")
        }
        val discriminator = discriminatorOf(type)
        return type.getElementDescriptor(1).elements { index ->
            val name = getElementName(index)
            val case = getElementDescriptor(index)
            val written = case.unwrapped()
            if (written.isNullable || written.kind != StructureKind.CLASS && written.kind != StructureKind.OBJECT) {
                refuse(at, "has the case $name, which is not written as a JSON object and so without its name")
            }
            if (discriminator in namesOf(written)) {
                refuse(at, "has the case $name with a field \"$discriminator\", where the name of the case goes")
            }
            "${quoted(name)}${contents(case, "$at($name)", around)}"
        }.joinToString("|", "sealed ${quoted(discriminator)}(", ")")
    }

    private fun SerialDescriptor.unwrapped(): SerialDescriptor =
        if (isInline) getElementDescriptor(0).unwrapped() else this

    private fun discriminatorOf(type: SerialDescriptor): String =
        type.annotations.filterIsInstance<JsonClassDiscriminator>().singleOrNull()?.discriminator ?: "type"

    private fun key(map: SerialDescriptor, at: String, around: List<SerialDescriptor>): String {
        val key = value(map.getElementDescriptor(0), "$at key", around)
        if (key.startsWith(NULLABLE)) refuse(at, "has nullable keys, and null and \"null\" are the same key in JSON")
        return key
    }

    private fun element(map: SerialDescriptor, at: String, around: List<SerialDescriptor>): String =
        value(map.getElementDescriptor(1), itemOf(at), around)

    private fun collection(type: SerialDescriptor): String = COLLECTIONS[type.serialName] ?: quoted(type.serialName)

    // the compiler's serializers do not write the name of the class, and of a hand-written one it is all we know
    private fun ownName(type: SerialDescriptor): String = if (type.isCompiled()) "" else quoted(type.serialName)

    private fun SerialDescriptor.isCompiled(): Boolean = javaClass.name.startsWith(COMPILED)

    private fun SerialDescriptor.namesOf(index: Int): List<String> {
        val aliases = getElementAnnotations(index).filterIsInstance<JsonNames>().flatMap { it.names.asList() }
        return listOf(getElementName(index)) + aliases.sorted()
    }

    private fun itemOf(at: String): String = "$at[]"

    private fun inside(at: String, field: String): String = if (at.isEmpty()) field else "$at.$field"

    // By identity, because a name says nothing about type arguments. A sealed interface has a new descriptor each
    // time it is asked for one, but its cases do not.
    private fun SerialDescriptor.isSameTypeAs(other: SerialDescriptor): Boolean {
        if (this === other) return true
        if (kind != PolymorphicKind.SEALED || other.kind != kind || serialName != other.serialName) return false
        val (cases, others) = getElementDescriptor(1) to other.getElementDescriptor(1)
        return (0 until cases.elementsCount).all { cases.getElementDescriptor(it) === others.getElementDescriptor(it) }
    }

    // sorted, because the order does not matter in JSON
    private fun SerialDescriptor.elements(shape: SerialDescriptor.(Int) -> String): List<String> =
        (0 until elementsCount).map { shape(it) }.sorted()

    private fun wordFor(kind: PrimitiveKind): String = when (kind) {
        PrimitiveKind.BOOLEAN -> "bool"
        PrimitiveKind.BYTE -> "i8"
        PrimitiveKind.SHORT -> "i16"
        PrimitiveKind.INT -> "i32"
        PrimitiveKind.LONG -> "i64"
        PrimitiveKind.FLOAT -> "f32"
        PrimitiveKind.DOUBLE -> "f64"
        PrimitiveKind.CHAR -> "char"
        PrimitiveKind.STRING -> "string"
    }

    private fun refuse(property: String, why: String): Nothing = throw UnfitEventException("$property $why")

    companion object {

        fun quoted(name: String): String = JsonPrimitive(name).toString()

        private const val NULLABLE = "?"
        private const val DEEPEST = 64
        private const val COMPILED = "kotlinx.serialization.internal.PluginGenerated"
        private const val JSON = "json"
        private const val JSON_PRIMITIVE = "json primitive"
        private val MAY_BE_NULL = setOf(JSON, JSON_PRIMITIVE)
        private val BUILT_IN = mapOf(
            "kotlin.Boolean" to "bool",
            "kotlin.Byte" to "i8",
            "kotlin.Short" to "i16",
            "kotlin.Int" to "i32",
            "kotlin.Long" to "i64",
            "kotlin.UByte" to "u8",
            "kotlin.UShort" to "u16",
            "kotlin.UInt" to "u32",
            "kotlin.ULong" to "u64",
            "kotlin.Float" to "f32",
            "kotlin.Double" to "f64",
            "kotlin.Char" to "char",
            "kotlin.String" to "string",
            "kotlinx.serialization.json.JsonElement" to JSON,
            "kotlinx.serialization.json.JsonPrimitive" to JSON_PRIMITIVE,
            "kotlinx.serialization.json.JsonObject" to "json object",
            "kotlinx.serialization.json.JsonArray" to "json array",
        )
        private val COLLECTIONS = mapOf(
            "kotlin.collections.ArrayList" to "list",
            "kotlin.Array" to "list",
            "kotlin.collections.LinkedHashSet" to "set",
            "kotlin.collections.LinkedHashMap" to "map",
        )
    }
}
