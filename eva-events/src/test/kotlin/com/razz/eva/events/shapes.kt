@file:Suppress("unused")

package com.razz.eva.events

import com.razz.eva.serialization.json.SensitiveSerializer
import kotlinx.serialization.Contextual
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Polymorphic
import kotlinx.serialization.Required
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.buildSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonContentPolymorphicSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.time.Duration

@Serializable
class Primitives(
    val bool: Boolean,
    val byte: Byte,
    val char: Char,
    val double: Double,
    val float: Float,
    val int: Int,
    val long: Long,
    val short: Short,
    val string: String,
    val ubyte: UByte,
    val uint: UInt,
    val ulong: ULong,
    val ushort: UShort,
)

@Serializable
class Contextuals(
    val amount: @Contextual BigDecimal,
    val at: @Contextual Instant,
    val id: @Contextual UUID,
    val on: @Contextual LocalDate?,
    val own: @Contextual Point,
    val took: Duration,
)

@Serializable
class Collections(
    val array: Array<Long>,
    val list: List<Long?>,
    val map: Map<String, List<Long>>,
    val maybe: List<Long>?,
    val set: Set<Long>,
    val wide: Map<Point, Long>,
)

@Serializable
class Optionals(
    val may: Long? = null,
    val must: Long?,
    @Required
    val required: Long = 0,
    val usual: Long = 0,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
class Names(
    @SerialName("total")
    val amount: Long,
    @JsonNames("older", "old")
    val now: Long,
    @SerialName("a:i64;b")
    val odd: String,
)

@Serializable
data class Point(val x: Long, val y: Long)

@Serializable
class YThenX(val y: Long, val x: Long)

@Serializable
class PointName(@SerialName("x") val east: Long, @SerialName("y") val north: Long)

@JvmInline
@Serializable
value class Cents(val amount: Long)

@Serializable
class CentsPoint(val x: Cents, val y: Cents)

@Serializable
class Box<T>(val value: T)

@Serializable
class Boxes(val number: Box<Long>, val pair: Pair<Long, String>, val text: Box<String?>)

@Serializable
class DeepInt(val pair: Pair<Pair<Pair<Int, Int>, Long>, Long>)

@Serializable
class DeepString(val pair: Pair<Pair<Pair<String, Int>, Long>, Long>)

@Serializable
data class Tree(val name: String, val children: List<Tree>)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
enum class Rail {
    SLOW,

    @JsonNames("QUICK")
    FAST,

    @SerialName("instant")
    INSTANT,
}

@Serializable
enum class RailReordered {
    @SerialName("instant")
    INSTANT,

    @OptIn(ExperimentalSerializationApi::class)
    @JsonNames("QUICK")
    FAST,
    SLOW,
}

@Serializable
sealed interface Method {

    @Serializable
    @SerialName("card")
    data class Card(val last4: String) : Method

    @Serializable
    @SerialName("cash")
    data object Cash : Method
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("kind")
sealed interface Expression {

    @Serializable
    @SerialName("add")
    class Add(val left: Expression, val right: Expression) : Expression

    @Serializable
    @SerialName("number")
    class Number(val value: Long) : Expression
}

/** The same as [Expression], as a class. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("kind")
sealed class Formula {

    @Serializable
    @SerialName("add")
    class Add(val left: Formula, val right: Formula) : Formula()

    @Serializable
    @SerialName("number")
    class Number(val value: Long) : Formula()
}

@Serializable
sealed interface Outcome<T> {

    @Serializable
    @SerialName("ok")
    class Ok<T>(val value: T) : Outcome<T>
}

@Serializable
class DeepOutcomes(val number: Outcome<Outcome<Long>>, val text: Outcome<Outcome<String>>)

/** Its only case has the name of the type itself. */
@Serializable
@SerialName("same")
sealed interface SameName {

    @Serializable
    @SerialName("same")
    class Only(val next: SameName?) : SameName
}

@Serializable
sealed interface Payer

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("kind")
sealed interface Payee

@Serializable
@SerialName("person")
class Person(val pays: Payee?) : Payer, Payee

@Serializable
class Jsons(val any: JsonElement, val array: JsonArray?, val `object`: JsonObject?, val primitive: JsonPrimitive)

object UpperCase : KSerializer<String> {
    override val descriptor = PrimitiveSerialDescriptor("UpperCase", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: String) = encoder.encodeString(value.uppercase())
    override fun deserialize(decoder: Decoder) = decoder.decodeString()
}

/** Says that it writes an object and writes a number. */
object PointAsNumber : KSerializer<Point> {
    override val descriptor = buildClassSerialDescriptor("PointAsNumber") {
        element("x", Long.serializer().descriptor)
        element("y", Long.serializer().descriptor)
    }

    override fun serialize(encoder: Encoder, value: Point) = encoder.encodeLong(value.x)
    override fun deserialize(decoder: Decoder) = Point(decoder.decodeLong(), 0)
}

object PointAsNothing : KSerializer<Point> {
    override val descriptor = buildClassSerialDescriptor("PointAsNothing")
    override fun serialize(encoder: Encoder, value: Point) = Unit
    override fun deserialize(decoder: Decoder) = Point(0, 0)
}

@Serializable
class HandWritten(
    @Serializable(PointAsNothing::class)
    val nothing: Point,
    @Serializable(PointAsNumber::class)
    val number: Point,
    @Serializable(UpperCase::class)
    val text: String,
)

@Serializable
sealed interface Contact {

    @Serializable
    @SerialName("post")
    data class Post(val street: String) : Contact

    /** Is written as the object it holds, so its name is written with it. */
    @JvmInline
    @Serializable
    @SerialName("letter")
    value class Letter(val post: Post) : Contact
}

@Serializable
data class OfContact(val contact: Contact)

@Serializable
sealed interface TextContact {

    /** Is written as a text, and nothing says which case it was. */
    @JvmInline
    @Serializable
    @SerialName("email")
    value class Email(val address: String) : TextContact
}

@Serializable
class OfTextContact(val contact: TextContact)

@Serializable
sealed interface MaybeContact {

    @JvmInline
    @Serializable
    @SerialName("maybe")
    value class Maybe(val post: Contact.Post?) : MaybeContact
}

@Serializable
class OfMaybeContact(val contact: MaybeContact)

@Serializable
sealed interface EnumContact {

    @Serializable
    @SerialName("role")
    enum class Role : EnumContact { ADMIN, }
}

@Serializable
class OfEnumContact(val contact: EnumContact)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
sealed interface TypedContact {

    @Serializable
    @SerialName("phone")
    class Phone(@JsonNames("type") val kind: String) : TypedContact
}

@Serializable
class OfTypedContact(val contact: TypedContact)

/** Has a field with a default at every place that a value can have inside another one. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
class Places(
    val contextual: @Contextual WalletTag,
    val inline: TagBox,
    val list: List<WalletTag>,
    val map: Map<String, WalletTag>,
    val byTag: Map<WalletTag, WalletTag>,
    val maybe: WalletTag?,
    val source: TagSource,
    @JsonNames("older")
    val renamed: WalletTag,
    @Serializable(PointAsNumber::class)
    val handWritten: Point,
    val pair: Pair<WalletTag, Long>,
    val any: JsonObject,
)

@JvmInline
@Serializable
value class TagBox(val tag: WalletTag)

@Serializable
sealed interface TagSource {

    @Serializable
    @SerialName("tagged")
    class Tagged(val tag: WalletTag, val since: Long = 0) : TagSource
}

@JvmInline
@Serializable
value class Note(val text: String?)

@Serializable
class WithNote(val note: Note)

@Serializable
class NullableNote(val note: Note?)

@Serializable
class NullableJson(val json: JsonElement?)

@Serializable
class NullableJsonPrimitive(val json: JsonPrimitive?)

class Unknown

object NullableUnknown : KSerializer<Unknown> {
    private val text = String.serializer().nullable
    override val descriptor = text.descriptor
    override fun serialize(encoder: Encoder, value: Unknown) = text.serialize(encoder, null)
    override fun deserialize(decoder: Decoder): Unknown = text.deserialize(decoder).let { Unknown() }
}

@Serializable
class OfUnknown(val unknown: @Contextual Unknown)

@Serializable
class NullableOfUnknown(val unknown: @Contextual Unknown?)

@Serializable
class GenericContextual(val boxes: List<@Contextual Box<String>>)

@Serializable
class Masked(@Serializable(SensitiveSerializer::class) val token: String)

@Serializable
class NullableKey(val totals: Map<String?, Long>)

interface Anything

@Serializable
class Open(val anything: @Polymorphic Anything)

object PointByContent : JsonContentPolymorphicSerializer<Point>(Point::class) {
    override fun selectDeserializer(element: JsonElement): DeserializationStrategy<Point> = Point.serializer()
}

@Serializable
class ByContent(@Serializable(PointByContent::class) val point: Point)

@OptIn(InternalSerializationApi::class, ExperimentalSerializationApi::class)
object PointWithoutWords : KSerializer<Point> {
    override val descriptor = buildSerialDescriptor("PointWithoutWords", SerialKind.CONTEXTUAL)
    override fun serialize(encoder: Encoder, value: Point) = encoder.encodeLong(value.x)
    override fun deserialize(decoder: Decoder) = Point(decoder.decodeLong(), 0)
}

@Serializable
class WithoutWords(@Serializable(PointWithoutWords::class) val point: Point)

@Serializable
class Endless<T>(val value: T, val next: Endless<T>?)

@Serializable
class OfEndless(val first: Endless<Long>)

@Serializable
class Deep(val points: Map<String, List<NullableNote>>)
