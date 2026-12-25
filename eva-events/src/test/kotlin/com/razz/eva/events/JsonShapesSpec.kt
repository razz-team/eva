package com.razz.eva.events

import com.razz.eva.serialization.json.JsonFormat
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.contextual
import kotlinx.serialization.serializer

private val shapes = JsonShapes(JsonFormat.json.serializersModule)

private inline fun <reified T> shapeOf(): String = shapes.shapeOf(serializer<T>().descriptor)

/** The pins in every service are made from these texts: a text that changes here breaks all of them. */
class JsonShapesSpec : FunSpec({

    test("numbers keep their width, and each primitive has its own word") {
        shapeOf<Primitives>() shouldBe """{"bool":bool;"byte":i8;"char":char;"double":f64;"float":f32;"int":i32;""" +
            """"long":i64;"short":i16;"string":string;"ubyte":u8;"uint":u32;"ulong":u64;"ushort":u16}"""
    }

    test("a contextual type is what its serializer says, by its name") {
        shapeOf<Contextuals>() shouldBe """{"amount":"BigDecimal"(string);"at":"Instant"(string);""" +
            """"id":"UUID"(string);"on":?"LocalDate"(string);"own":{"x":i64;"y":i64};""" +
            """"took":"kotlin.time.Duration"(string)}"""
    }

    test("a contextual type takes the serializer of the format's own module") {
        val module = SerializersModule { contextual(NullableUnknown) }
        JsonShapes(module).shapeOf(serializer<OfUnknown>().descriptor) shouldBe """{"unknown":?string}"""
    }

    test("a list is not a set, and null inside is not null outside") {
        shapeOf<Collections>() shouldBe """{"array":list<i64>;"list":list<?i64>;"map":map<string,list<i64>>;""" +
            """"maybe":?list<i64>;"set":set<i64>;"wide":map<{"x":i64;"y":i64},i64>}"""
    }

    test("a default is marked, unless the field is required") {
        shapeOf<Optionals>() shouldBe """{"may"=:?i64;"must":?i64;"required":i64;"usual"=:i64}"""
    }

    test("names are quoted, and aliases belong to them") {
        shapeOf<Names>() shouldBe """{"a:i64;b":string;"now"/"old"/"older":i64;"total":i64}"""
    }

    test("what a class, a property or a value class is called in Kotlin does not matter, nor does the order") {
        val point = """{"x":i64;"y":i64}"""
        shapeOf<Point>() shouldBe point
        shapeOf<YThenX>() shouldBe point
        shapeOf<PointName>() shouldBe point
        shapeOf<CentsPoint>() shouldBe point
    }

    test("a generic type is what it holds") {
        shapeOf<Boxes>() shouldBe """{"number":{"value":i64};"pair":"kotlin.Pair"{"first":i64;"second":string};""" +
            """"text":{"value":?string}}"""
        shapeOf<DeepInt>() shouldNotBe shapeOf<DeepString>()
    }

    test("a type that contains itself points back at it") {
        shapeOf<Tree>() shouldBe """{"children":list<^1>;"name":string}"""
        shapeOf<Expression>() shouldBe
            """sealed "kind"("add"{"left":^2;"right":^2}|"number"{"value":i64})"""
        shapeOf<Formula>() shouldBe shapeOf<Expression>()
        shapeOf<SameName>() shouldBe """sealed "type"("same"{"next":?^2})"""
    }

    test("a type inside another one that only looks like it does not point back") {
        fun outcome(of: String) = """sealed "type"("ok"{"value":sealed "type"("ok"{"value":$of})})"""
        shapeOf<DeepOutcomes>() shouldBe """{"number":${outcome("i64")};"text":${outcome("string")}}"""
        shapeOf<Payer>() shouldBe """sealed "type"("person"{"pays":?sealed "kind"("person"^2)})"""
    }

    test("an enum is its values with their aliases") {
        shapeOf<Rail>() shouldBe """enum("FAST"/"QUICK"|"SLOW"|"instant")"""
        shapeOf<RailReordered>() shouldBe shapeOf<Rail>()
    }

    test("a sealed type is its cases with their names") {
        shapeOf<Method>() shouldBe """sealed "type"("card"{"last4":string}|"cash"{})"""
        shapeOf<Contact>() shouldBe """sealed "type"("letter"{"street":string}|"post"{"street":string})"""
        listOf(Contact.Post("a"), Contact.Letter(Contact.Post("b"))).map(::OfContact).forEach { contact ->
            JsonFormat.json.decodeFromString<OfContact>(JsonFormat.json.encodeToString(contact)) shouldBe contact
        }
    }

    test("JSON stays JSON") {
        shapeOf<Jsons>() shouldBe
            """{"any":json;"array":?json array;"object":?json object;"primitive":json primitive}"""
    }

    test("a hand-written serializer goes by its name") {
        shapeOf<HandWritten>() shouldBe """{"nothing":"PointAsNothing"{};""" +
            """"number":"PointAsNumber"{"x":i64;"y":i64};"text":"UpperCase"(string)}"""
    }

    test("a value class around a nullable is nullable") {
        shapeOf<WithNote>() shouldBe """{"note":?string}"""
    }

    context("a field that is missing is found wherever it is, and nothing else is") {
        val tag = """{"name":"a","label":"b"}"""
        val short = """{"name":"a"}"""
        val whole = """{"contextual":$tag,"inline":$tag,"list":[$tag],"map":{"private":$tag},"byTag":[$tag,$tag],""" +
            """"maybe":null,"source":{"type":"tagged","tag":$tag,"since":1},"older":$tag,"handWritten":{"x":1},""" +
            """"pair":{"first":$tag,"second":1},"any":{"tag":$short}}"""

        fun absentIn(json: String) =
            shapes.absentField(serializer<Places>().descriptor, JsonFormat.json.parseToJsonElement(json))

        test("nothing is missing where an alias, a hand-written class, JSON or null is") {
            absentIn(whole) shouldBe null
        }

        mapOf(
            """"contextual":$tag""" to ("contextual.label" to """"contextual":$short"""),
            """"inline":$tag""" to ("inline.label" to """"inline":$short"""),
            """"list":[$tag]""" to ("list[].label" to """"list":[$tag,$short]"""),
            """"map":{"private":$tag}""" to ("map[].label" to """"map":{"private":$short}"""),
            """"byTag":[$tag,$tag]""" to ("byTag[].label" to """"byTag":[$short,$tag]"""),
            """"maybe":null""" to ("maybe.label" to """"maybe":$short"""),
            ""","since":1""" to ("source.since" to ""),
            """"tag":$tag,"since"""" to ("source.tag.label" to """"tag":$short,"since""""),
            """"older":$tag""" to ("renamed.label" to """"older":$short"""),
            ""","older":$tag""" to ("renamed" to ""),
            """"first":$tag""" to ("pair.first.label" to """"first":$short"""),
        ).forEach { (part, missing) ->
            test("${missing.first} is") {
                whole shouldContain part
                absentIn(whole.replace(part, missing.second)) shouldBe missing.first
            }
        }

        test("a value of a map is one as well as its key") {
            absentIn(whole.replace(""""byTag":[$tag,$tag]""", """"byTag":[$tag,$short]""")) shouldBe "byTag[].label"
        }

        test("a case nobody knows, and a value of another kind, are left to the decoding") {
            absentIn(whole.replace("tagged", "stamped")) shouldBe null
            absentIn(whole.replace(""""list":[$tag]""", """"list":5""")) shouldBe null
        }
    }

    context("what could not be read back as it was written is refused") {
        val nullTwice = "is nullable around something that can be null itself, and a reader cannot tell the two apart"
        val withoutWords = "has a serializer that does not say what it writes"
        val withoutName = "which is not written as a JSON object and so without its name"
        val nullableUnknown = JsonShapes(SerializersModule { contextual(NullableUnknown) })
        mapOf(
            "note $nullTwice" to { shapeOf<NullableNote>() },
            "points[][].note $nullTwice" to { shapeOf<Deep>() },
            "json $nullTwice" to { shapeOf<NullableJson>() },
            "json $nullTwice " to { shapeOf<NullableJsonPrimitive>() },
            "unknown $nullTwice" to { nullableUnknown.shapeOf(serializer<NullableOfUnknown>().descriptor) },
            "unknown has no serializer: EventFormat has none for Unknown" to { shapeOf<OfUnknown>() },
            "boxes[] is a generic @Contextual type" to { shapeOf<GenericContextual>() },
            "token is masked, so nobody can read it" to { shapeOf<Masked>() },
            "totals has nullable keys, and null and \"null\" are the same key in JSON" to { shapeOf<NullableKey>() },
            "anything is an open polymorphic type, and a reader cannot know every class of it" to { shapeOf<Open>() },
            "point has a hand-written polymorphic serializer that does not list its cases" to { shapeOf<ByContent>() },
            "point $withoutWords" to { shapeOf<WithoutWords>() },
            "contact has the case email, $withoutName" to { shapeOf<OfTextContact>() },
            "contact has the case maybe, $withoutName" to { shapeOf<OfMaybeContact>() },
            "contact has the case role, $withoutName" to { shapeOf<OfEnumContact>() },
            "contact has the case phone with a field \"type\", where the name of the case goes" to
                { shapeOf<OfTypedContact>() },
        ).forEach { (message, shape) ->
            test(message) {
                shouldThrow<UnfitEventException> { shape() }.message shouldBe message.trim()
            }
        }

        test("a generic type that contains itself") {
            shouldThrow<UnfitEventException> { shapeOf<OfEndless>() }.message shouldStartWith "first.next.next.next"
        }
    }
})
