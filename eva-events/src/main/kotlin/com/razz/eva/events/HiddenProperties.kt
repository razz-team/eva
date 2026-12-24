package com.razz.eva.events

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.EncodeDefault.Mode.NEVER
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.MetaSerializable
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlin.reflect.KClass
import kotlin.reflect.KProperty
import kotlin.reflect.KType
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.hasAnnotation
import kotlin.reflect.full.superclasses

/**
 * A property of this class, or of a serializable class it holds, that can be left out of the JSON while its descriptor
 * does not say so. A reader would take its default for the value.
 */
internal fun KClass<*>.hiddenProperty(): String? = hiddenProperty(mutableSetOf())

private fun KClass<*>.hiddenProperty(seen: MutableSet<KClass<*>>): String? {
    if (!seen.add(this)) return null
    val properties = writtenProperties()
    val here = properties.firstNotNullOfOrNull { property ->
        property.hiddenBy()?.let { "$simpleName.${property.name} is $it" }
    }
    return here
        ?: properties.filterNot { it.hasAnnotation<Serializable>() }
            .firstNotNullOfOrNull { it.returnType.hiddenProperty(seen) }
        ?: sealedSubclasses.firstNotNullOfOrNull { it.hiddenProperty(seen) }
}

private fun KType.hiddenProperty(seen: MutableSet<KClass<*>>): String? = when {
    // it names a serializer, so its class does not decide what is written
    hasAnnotation<Serializable>() -> null
    else -> (classifier as? KClass<*>)?.hiddenProperty(seen)
        ?: arguments.firstNotNullOfOrNull { it.type?.hiddenProperty(seen) }
}

// The parents' too, private ones included, as far up as the parents are serializable themselves.
private fun KClass<*>.writtenProperties(): List<KProperty<*>> {
    if (!isWrittenByItsProperties()) return listOf()
    return declaredMemberProperties + superclasses.flatMap { it.writtenProperties() }
}

@OptIn(ExperimentalSerializationApi::class)
private fun KProperty<*>.hiddenBy(): String? = when {
    hasAnnotation<Transient>() -> "@Transient"
    findAnnotation<EncodeDefault>()?.mode == NEVER -> "@EncodeDefault(NEVER)"
    else -> null
}

@OptIn(ExperimentalSerializationApi::class)
private fun KClass<*>.isWrittenByItsProperties(): Boolean = annotations.any { annotation ->
    when (annotation) {
        is Serializable -> annotation.with == KSerializer::class
        else -> annotation.annotationClass.hasAnnotation<MetaSerializable>()
    }
}
