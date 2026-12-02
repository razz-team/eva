package com.razz.eva.uow.params.kotlinx.compiler

import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirRegularClassChecker
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.declarations.getAnnotationByClassId
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.declarations.toAnnotationClassId
import org.jetbrains.kotlin.fir.declarations.utils.hasBackingField
import org.jetbrains.kotlin.fir.expressions.FirAnnotation
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirGetClassCall
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression
import org.jetbrains.kotlin.fir.resolve.lookupSuperTypes
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.resolve.toRegularClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirClassLikeSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.fir.types.customAnnotations
import org.jetbrains.kotlin.fir.types.isMarkedNullable
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.types.type
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * eva writes a ModelParam's id with the serializer of the id's run-time class, which it finds when it writes the
 * params. This checker fails the compile where that lookup would fail, would pick another class than the declared
 * one, or would ignore a serializer chosen for the id at the field or in the file.
 */
object ModelParamIdChecker : FirRegularClassChecker(MppCheckerKind.Common) {

    private val SERIALIZATION = FqName("kotlinx.serialization")
    private val SERIALIZABLE = ClassId(SERIALIZATION, Name.identifier("Serializable"))
    private val META_SERIALIZABLE = ClassId(SERIALIZATION, Name.identifier("MetaSerializable"))
    private val CONTEXTUAL = ClassId(SERIALIZATION, Name.identifier("Contextual"))
    private val POLYMORPHIC = ClassId(SERIALIZATION, Name.identifier("Polymorphic"))
    private val TRANSIENT = ClassId(SERIALIZATION, Name.identifier("Transient"))
    private val USE_SERIALIZERS = ClassId(SERIALIZATION, Name.identifier("UseSerializers"))
    private val USE_CONTEXTUAL = ClassId(SERIALIZATION, Name.identifier("UseContextualSerialization"))
    private val K_SERIALIZER = ClassId(SERIALIZATION, Name.identifier("KSerializer"))
    private val MODEL_PARAM = ClassId(FqName("com.razz.eva.uow"), Name.identifier("ModelParam"))
    private val WITH = Name.identifier("with")

    context(context: CheckerContext, reporter: DiagnosticReporter)
    @OptIn(DirectDeclarationsAccess::class)
    override fun check(declaration: FirRegularClass) {
        val session = context.session
        // A class with a serializer of its own is written by it, not field by field.
        if (!declaration.symbol.isSerializable(session) || declaration.namesSerializer(session)) return
        val file = FileChoices(context.containingFileSymbol?.resolvedAnnotationsWithArguments ?: listOf(), session)
        declaration.declarations.filterIsInstance<FirProperty>().forEach { property ->
            val written = property.hasBackingField &&
                !property.hasAnnotation(TRANSIENT, session) &&
                !property.namesSerializer(session)
            if (written) checkType(property, property.returnTypeRef.coneType, file, session)
        }
    }

    // A type that names its serializer, or that a file serializer writes, is written by it, so nothing under it is
    // checked.
    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkType(property: FirProperty, type: ConeKotlinType, file: FileChoices, session: FirSession) {
        if (type.customAnnotations.any { it.isSerializableWith(session) }) return
        val classType = type as? ConeClassLikeType ?: return
        if (classType.lookupTag.classId in file.serialized) return
        if (classType.lookupTag.classId == MODEL_PARAM) checkId(property, classType, file, session)
        classType.typeArguments.forEach { argument -> argument.type?.let { checkType(property, it, file, session) } }
    }

    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkId(property: FirProperty, modelParam: ConeClassLikeType, file: FileChoices, session: FirSession) {
        val id = modelParam.typeArguments.firstOrNull()?.type ?: return
        val idClass = id.toRegularClassSymbol(session) ?: return
        // kotlinx writes an enum without @Serializable with a serializer it makes for it.
        val serializable = idClass.classKind == ClassKind.ENUM_CLASS || idClass.isSerializable(session)
        val contextual = id.customAnnotations.any { it.toAnnotationClassId(session) == CONTEXTUAL } ||
            idClass.classId in file.contextual
        val chosen = id.customAnnotations.any {
            it.isSerializableWith(session) || it.toAnnotationClassId(session) == POLYMORPHIC
        } || idClass.classId in file.serialized
        val open = idClass.resolvedStatus.modality != Modality.FINAL || idClass.typeParameterSymbols.isNotEmpty()
        val error = when {
            open -> ModelParamErrors.MODEL_PARAM_ID_NOT_FINAL
            chosen || serializable && contextual -> ModelParamErrors.MODEL_PARAM_ID_SERIALIZER_IGNORED
            !serializable && !contextual -> ModelParamErrors.MODEL_PARAM_ID_WITHOUT_SERIALIZER
            else -> null
        }
        error?.let { reporter.reportOn(property.source, it, idClass.classId.asSingleFqName().asString()) }
    }

    // Serializable as the plugin reads it: @Serializable, or an annotation that is itself @MetaSerializable.
    private fun FirClassLikeSymbol<*>.isSerializable(session: FirSession) =
        resolvedAnnotationClassIds.any { annotation ->
            annotation == SERIALIZABLE ||
                session.symbolProvider.getClassLikeSymbolByClassId(annotation)
                    ?.hasAnnotation(META_SERIALIZABLE, session) == true
        }

    private fun FirRegularClass.namesSerializer(session: FirSession) =
        getAnnotationByClassId(SERIALIZABLE, session)?.isSerializableWith(session) == true

    private fun FirProperty.namesSerializer(session: FirSession) =
        getAnnotationByClassId(SERIALIZABLE, session)?.isSerializableWith(session) == true

    private fun FirAnnotation.isSerializableWith(session: FirSession) =
        toAnnotationClassId(session) == SERIALIZABLE && argumentMapping.mapping.containsKey(WITH)

    /** The id classes a file's @UseSerializers and @UseContextualSerialization name. */
    private class FileChoices(annotations: List<FirAnnotation>, session: FirSession) {

        val serialized: Set<ClassId> = classLiterals(annotations, USE_SERIALIZERS, session)
            .mapNotNull { serializer -> serializer.toRegularClassSymbol(session)?.serializedClass(session) }
            .toSet()

        val contextual: Set<ClassId> = classLiterals(annotations, USE_CONTEXTUAL, session)
            .mapNotNull { type -> type.toRegularClassSymbol(session)?.classId }
            .toSet()

        private fun classLiterals(annotations: List<FirAnnotation>, annotation: ClassId, session: FirSession) =
            annotations.filter { it.toAnnotationClassId(session) == annotation }
                .flatMap { it.argumentMapping.mapping.values }
                .flatMap(::classLiterals)

        private fun classLiterals(expression: FirExpression): List<ConeKotlinType> = when (expression) {
            is FirGetClassCall -> listOfNotNull(expression.resolvedType.typeArguments.firstOrNull()?.type)
            is FirVarargArgumentsExpression -> expression.arguments.flatMap(::classLiterals)
            else -> listOf()
        }

        // The class a serializer writes: the type argument of the KSerializer it implements, through a base class or
        // an interface as well. kotlinx does not apply a serializer of a nullable type to a non-null property.
        private fun FirRegularClassSymbol.serializedClass(session: FirSession): ClassId? = lookupSuperTypes(
            listOf(this),
            lookupInterfaces = true,
            deep = true,
            useSiteSession = session,
            substituteTypes = true,
        ).firstOrNull { it.lookupTag.classId == K_SERIALIZER }
            ?.typeArguments?.firstOrNull()?.type?.takeUnless { it.isMarkedNullable }
            ?.toRegularClassSymbol(session)?.classId
    }
}
