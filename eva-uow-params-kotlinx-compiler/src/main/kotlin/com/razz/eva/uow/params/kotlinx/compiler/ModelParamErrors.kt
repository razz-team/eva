package com.razz.eva.uow.params.kotlinx.compiler

import org.jetbrains.kotlin.diagnostics.KtDiagnosticFactoryToRendererMap
import org.jetbrains.kotlin.diagnostics.KtDiagnosticsContainer
import org.jetbrains.kotlin.diagnostics.error1
import org.jetbrains.kotlin.diagnostics.rendering.BaseDiagnosticRendererFactory
import org.jetbrains.kotlin.diagnostics.rendering.CommonRenderers
import org.jetbrains.kotlin.psi.KtElement

object ModelParamErrors : KtDiagnosticsContainer() {

    val MODEL_PARAM_ID_WITHOUT_SERIALIZER by error1<KtElement, String>()
    val MODEL_PARAM_ID_SERIALIZER_IGNORED by error1<KtElement, String>()
    val MODEL_PARAM_ID_NOT_FINAL by error1<KtElement, String>()

    override fun getRendererFactory(): BaseDiagnosticRendererFactory = Renderers

    private object Renderers : BaseDiagnosticRendererFactory() {
        override val MAP by KtDiagnosticFactoryToRendererMap("ModelParam") { map ->
            map.put(
                MODEL_PARAM_ID_WITHOUT_SERIALIZER,
                "The ModelParam id class ''{0}'' has no serializer, and eva writes the id with its class''s " +
                    "serializer. Annotate the id class with @Serializable, or mark the type argument @Contextual " +
                    "if the format registers a serializer for it.",
                CommonRenderers.STRING,
            )
            map.put(
                MODEL_PARAM_ID_SERIALIZER_IGNORED,
                "A serializer chosen for the ModelParam id at the field or in the file is not used: eva writes the " +
                    "id with the serializer of the id class ''{0}''. Remove the choice from the type argument or the " +
                    "file, and put a serializer the id needs on the id class.",
                CommonRenderers.STRING,
            )
            map.put(
                MODEL_PARAM_ID_NOT_FINAL,
                "The ModelParam id type ''{0}'' is not a final, non-generic class, and eva writes the id with the " +
                    "serializer of its run-time class. Declare the id with a final, non-generic class.",
                CommonRenderers.STRING,
            )
        }
    }
}
