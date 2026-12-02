package com.razz.eva.uow

import com.razz.eva.domain.Identifiable
import com.razz.eva.domain.Model
import com.razz.eva.domain.ModelId
import com.razz.eva.uow.ModelParam.Serializer
import java.time.Duration
import kotlinx.serialization.ContextualSerializer
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.serializerOrNull

@Serializable(with = Serializer::class)
class ModelParam<MID : ModelId<out Comparable<*>>, M : Model<MID, *>> private constructor(
    private var model: M?,
    private val id: MID,
    private val staleAfter: Duration?,
    private val modelQueries: suspend (MID) -> M,
) : Identifiable<MID> {

    private constructor(model: M, staleAfter: Duration?, modelQueries: suspend (MID) -> M) :
        this(model, model.id(), staleAfter, modelQueries)
    private constructor(id: MID, modelQueries: suspend (MID) -> M) : this(null, id, null, modelQueries)

    override fun id(): MID = id
    suspend fun model(): M {
        val currentModel = model
        return if (currentModel == null || isStale(currentModel)) {
            val newModel = modelQueries(id)
            model = newModel
            newModel
        } else {
            currentModel
        }
    }

    private fun isStale(heldModel: M): Boolean {
        val staleAfterNanos = staleAfter?.toNanos() ?: return false
        val heldNanos = heldModel.heldNanos() ?: return false
        return heldNanos > staleAfterNanos
    }

    /**
     * Writes a [ModelParam] as its id, with the serializer of the id's run-time class, so a `ModelParam<MID, M>`
     * field needs no serializer for `M`. A serializer chosen for the id type at the field is not used: redact on the
     * id class. An id class without a serializer fails the write, or the compile under eva's params compiler plugin.
     * It cannot decode: params are never read back.
     */
    object Serializer : KSerializer<ModelParam<*, *>> {

        @OptIn(ExperimentalSerializationApi::class)
        override val descriptor: SerialDescriptor =
            SerialDescriptor("com.razz.eva.uow.ModelParam", ContextualSerializer(ModelId::class).descriptor)

        override fun serialize(encoder: Encoder, value: ModelParam<*, *>) {
            val id: Any = value.id
            // An enum entry with a body is an anonymous subclass, which has no serializer of its own.
            val idClass = (id as? Enum<*>)?.declaringJavaClass ?: id.javaClass
            val idSerializer = encoder.serializersModule.serializerOrNull(idClass)
                ?: throw SerializationException("ModelParam cannot write its id: ${idClass.name} has no serializer")
            encoder.encodeSerializableValue(idSerializer, id)
        }

        override fun deserialize(decoder: Decoder): ModelParam<*, *> =
            error("A ModelParam cannot be decoded: params are written for the audit and never read back")
    }

    companion object Factory {

        fun <MID : ModelId<out Comparable<*>>, M : Model<MID, *>> InstantiationContext.modelParam(
            model: M,
            modelQueries: suspend (MID) -> M,
        ): ModelParam<MID, M> {
            return modelParam(model, null, modelQueries)
        }

        fun <MID : ModelId<out Comparable<*>>, M : Model<MID, *>> InstantiationContext.modelParam(
            model: M,
            staleAfter: Duration?,
            modelQueries: suspend (MID) -> M,
        ): ModelParam<MID, M> {
            // On retry re-query only a persisted model; New/Dirty lack a committed identity, so hold them.
            return if (attempt == 0 || !model.isPersisted()) {
                ModelParam(model, staleAfter, modelQueries)
            } else {
                ModelParam(model.id(), modelQueries)
            }
        }

        fun <MID : ModelId<out Comparable<*>>, M : Model<MID, *>> InstantiationContext.Internal.constantModelParam(
            model: M,
        ): ModelParam<MID, M> {
            return ModelParam(model, null) { model }
        }

        fun <MID : ModelId<out Comparable<*>>, M : Model<MID, *>> idModelParam(
            modelId: MID,
            modelQueries: suspend (MID) -> M,
        ): ModelParam<MID, M> {
            return ModelParam(modelId, modelQueries)
        }

        @Deprecated(
            message = "idModelParam re-reads the model inside the uow and would not see the enclosing uow's " +
                "uncommitted changes; pass the in-memory model with constantModelParam instead",
            level = DeprecationLevel.ERROR,
        )
        fun <MID : ModelId<out Comparable<*>>, M : Model<MID, *>> InstantiationContext.Internal.idModelParam(
            modelId: MID,
            modelQueries: suspend (MID) -> M,
        ): ModelParam<MID, M> = error("idModelParam is not callable from within a uow")
    }
}
