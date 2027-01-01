// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import com.github.albertocavalcante.gvy.gls.documentation.Documentation
import com.github.javaparser.Range
import com.github.javaparser.ast.CompilationUnit
import com.github.javaparser.ast.body.AnnotationDeclaration
import com.github.javaparser.ast.body.AnnotationMemberDeclaration
import com.github.javaparser.ast.body.CallableDeclaration
import com.github.javaparser.ast.body.ConstructorDeclaration
import com.github.javaparser.ast.body.EnumDeclaration
import com.github.javaparser.ast.body.FieldDeclaration
import com.github.javaparser.ast.body.MethodDeclaration
import com.github.javaparser.ast.body.Parameter
import com.github.javaparser.ast.body.TypeDeclaration
import com.github.javaparser.ast.comments.JavadocComment
import com.github.javaparser.ast.nodeTypes.NodeWithTypeParameters
import com.github.javaparser.ast.type.TypeParameter
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException

private val logger = KotlinLogging.logger {}
private val WHITESPACE_RUN = Regex("\\s+")
private const val DOC_FALLBACK_LENGTH = 200

internal fun Range.toJavaSourceSpan(): SourceSpan = SourceSpan(
    begin.line - 1,
    begin.column - 1,
    end.line - 1,
    end.column,
)

internal fun findJavaTypeDeclaration(
    unit: CompilationUnit,
    qualifiedName: String,
    checkCancelled: () -> Unit,
): TypeDeclaration<*>? = unit.findAll(TypeDeclaration::class.java).singleOrNull { declaration ->
    checkCancelled()
    val packageName = unit.packageDeclaration.map { it.nameAsString }.orElse("")
    val packagePrefix = if (packageName.isEmpty()) "" else "$packageName."
    val typeNames = javaTypeNames(declaration, checkCancelled) ?: return@singleOrNull false
    packagePrefix + typeNames.binaryName == qualifiedName || packagePrefix + typeNames.sourceName == qualifiedName
}

internal data class JavaCallableQuery(
    val className: String,
    val memberName: String? = null,
    val parameterCount: Int? = null,
    val parameterTypes: List<String>? = null,
)

internal fun inspectMethodInUnit(
    unit: CompilationUnit,
    query: JavaCallableQuery,
    checkCancelled: () -> Unit,
): JavaSourceInspector.InspectionResult? {
    val methodName = query.memberName ?: return null
    val classDecl = findJavaTypeDeclaration(unit, query.className, checkCancelled) ?: return null
    val candidates = classDecl.members.filterIsInstance<MethodDeclaration>().filter { method ->
        checkCancelled()
        method.nameAsString == methodName
    }
    val selected = selectCallableOverload(candidates, query.parameterCount, query.parameterTypes)
    if (selected != null) {
        return buildCallableInspectionResult(selected)
    }
    if (classDecl is AnnotationDeclaration && (query.parameterCount == null || query.parameterCount == 0)) {
        return inspectAnnotationMemberInType(classDecl, methodName, checkCancelled)
    }
    return null
}

internal fun inspectConstructorInUnit(
    unit: CompilationUnit,
    className: String,
    parameterCount: Int?,
    parameterTypes: List<String>?,
    checkCancelled: () -> Unit,
): JavaSourceInspector.InspectionResult? {
    val classDecl = findJavaTypeDeclaration(unit, className, checkCancelled) ?: return null
    val candidates = classDecl.members.filterIsInstance<ConstructorDeclaration>()
    checkCancelled()
    val selected = selectCallableOverload(candidates, parameterCount, parameterTypes) ?: return null
    return buildCallableInspectionResult(selected)
}

@Suppress("ReturnCount")
internal fun inspectFieldInUnit(
    unit: CompilationUnit,
    className: String,
    fieldName: String,
    checkCancelled: () -> Unit,
): JavaSourceInspector.InspectionResult? {
    val classDecl = findJavaTypeDeclaration(unit, className, checkCancelled) ?: return null
    for (field in classDecl.members.filterIsInstance<FieldDeclaration>()) {
        checkCancelled()
        val variable = field.variables.firstOrNull { it.nameAsString == fieldName } ?: continue
        val lineNumber = variable.name.begin.map { it.line }.orElse(0)
        if (lineNumber <= 0) return null
        val doc = field.javadocComment.orElse(null)?.let(::parseJavadocComment) ?: Documentation()
        return buildNamedInspectionResult(field.range.orElse(null), variable.name.range.orElse(null), lineNumber, doc)
    }
    val entry = (classDecl as? EnumDeclaration)?.entries?.firstOrNull {
        checkCancelled()
        it.nameAsString == fieldName
    } ?: return null
    val lineNumber = entry.name.begin.map { it.line }.orElse(0)
    if (lineNumber <= 0) return null
    val doc = entry.javadocComment.orElse(null)?.let(::parseJavadocComment) ?: Documentation()
    return buildNamedInspectionResult(entry.range.orElse(null), entry.name.range.orElse(null), lineNumber, doc)
}

internal fun inspectAnnotationMemberInUnit(
    unit: CompilationUnit,
    className: String,
    memberName: String,
    checkCancelled: () -> Unit,
): JavaSourceInspector.InspectionResult? {
    val annotationDecl = findJavaTypeDeclaration(unit, className, checkCancelled) as? AnnotationDeclaration
        ?: return null
    return inspectAnnotationMemberInType(annotationDecl, memberName, checkCancelled)
}

private fun inspectAnnotationMemberInType(
    annotationDecl: AnnotationDeclaration,
    memberName: String,
    checkCancelled: () -> Unit,
): JavaSourceInspector.InspectionResult? {
    val member = annotationDecl.members.filterIsInstance<AnnotationMemberDeclaration>().firstOrNull {
        checkCancelled()
        it.nameAsString == memberName
    } ?: return null
    val lineNumber = member.name.begin.map { it.line }.orElse(0)
    if (lineNumber <= 0) return null
    val doc = member.javadocComment.orElse(null)?.let(::parseJavadocComment) ?: Documentation()
    return buildNamedInspectionResult(member.range.orElse(null), member.name.range.orElse(null), lineNumber, doc)
}

private fun buildCallableInspectionResult(callable: CallableDeclaration<*>): JavaSourceInspector.InspectionResult? {
    val lineNumber = callable.name.begin.map { it.line }.orElse(0)
    if (lineNumber <= 0) return null
    val doc = callable.javadocComment.orElse(null)?.let(::parseJavadocComment) ?: Documentation()
    return buildNamedInspectionResult(callable.range.orElse(null), callable.name.range.orElse(null), lineNumber, doc)
}

private fun buildNamedInspectionResult(
    declarationRange: Range?,
    nameRange: Range?,
    lineNumber: Int,
    doc: Documentation,
): JavaSourceInspector.InspectionResult {
    val declSpan = declarationRange?.toJavaSourceSpan()
    val nameSpan = nameRange?.toJavaSourceSpan()
    val definition = if (declSpan != null && nameSpan != null) SourceDefinition(declSpan, nameSpan, doc) else null
    return JavaSourceInspector.InspectionResult(lineNumber, doc, definition)
}

@Suppress("ReturnCount")
internal fun <T : CallableDeclaration<*>> selectCallableOverload(
    candidates: List<T>,
    parameterCount: Int?,
    parameterTypes: List<String>?,
): T? {
    if (candidates.isEmpty()) return null
    if (parameterTypes != null) {
        val expected = parameterTypes.map(::normalizeSimpleErasedType)
        val exactMatches = candidates.filter { callable ->
            val typeParamErasures = collectTypeParameterErasures(callable)
            callable.parameters.map { normalizeParameterType(it, typeParamErasures) } == expected
        }
        if (exactMatches.size == 1) return exactMatches.single()
        if (exactMatches.size > 1) return null
        val varargsMatches = candidates.filter { callable -> matchesJavaVarargs(callable, expected) }
        return varargsMatches.singleOrNull()
    }
    if (parameterCount != null) {
        val sameArity = candidates.filter { it.parameters.size == parameterCount }
        val varargs = candidates.filter { callable ->
            val params = callable.parameters
            params.lastOrNull()?.isVarArgs == true && parameterCount >= params.size - 1
        }
        return when {
            sameArity.size == 1 && varargs.isEmpty() -> sameArity.single()
            sameArity.isEmpty() && varargs.size == 1 -> varargs.single()
            else -> null
        }
    }
    return candidates.singleOrNull()
}

private fun matchesJavaVarargs(callable: CallableDeclaration<*>, expected: List<String>): Boolean {
    val params = callable.parameters
    val last = params.lastOrNull()?.takeIf { it.isVarArgs && expected.size >= params.size - 1 } ?: return false
    val erasures = collectTypeParameterErasures(callable)
    val fixedCount = params.size - 1
    val prefixMatches = (0 until fixedCount).all { idx ->
        normalizeParameterType(params[idx], erasures) == expected[idx]
    }
    if (!prefixMatches) return false
    val varargArrayType = normalizeParameterType(last, erasures)
    val varargElementType = varargArrayType.removeSuffix("[]")
    return (fixedCount until expected.size).all { idx ->
        expected[idx] == varargElementType || (expected.size == params.size && expected[idx] == varargArrayType)
    }
}

internal fun normalizeParameterType(param: Parameter, typeParamErasures: Map<String, String> = emptyMap()): String {
    val raw = normalizeSimpleErasedType(param.typeAsString)
    val erased = if (typeParamErasures.isEmpty()) {
        raw
    } else {
        var base = raw
        var dims = 0
        while (base.endsWith("[]")) {
            base = base.removeSuffix("[]")
            dims++
        }
        val resolved = typeParamErasures[base]
        if (resolved != null) resolved + "[]".repeat(dims) else raw
    }
    return if (param.isVarArgs) "$erased[]" else erased
}

private fun collectTypeParameterErasures(callable: CallableDeclaration<*>): Map<String, String> {
    val scopes = mutableListOf<List<TypeParameter>>()
    var parent = callable.parentNode.orElse(null)
    while (parent != null) {
        if (parent is NodeWithTypeParameters<*>) scopes.add(parent.typeParameters)
        parent = parent.parentNode.orElse(null)
    }
    // Resolve enclosing class type-variable scopes before method-level type parameters so method-level
    // shadowing (e.g. `<T extends CharSequence>` inside `class Box<T extends Number, U extends T>`)
    // never corrupts class-level bounds (`U` remains `Number`).
    var resolved = emptyMap<String, String>()
    for (scope in scopes.asReversed() + listOf(callable.typeParameters)) {
        if (scope.isEmpty()) continue
        val combined = LinkedHashMap<String, String>(resolved)
        for (tp in scope) {
            combined[tp.nameAsString] = tp.typeBound.firstOrNull()?.asString()?.let(::normalizeSimpleErasedType)
                ?: "Object"
        }
        resolved = combined.keys.associateWith { name ->
            val visited = hashSetOf(name)
            var current = combined[name] ?: "Object"
            while (current in combined && visited.add(current)) {
                current = combined[current] ?: "Object"
            }
            if (current in combined) "Object" else current
        }
    }
    return resolved
}

internal fun normalizeSimpleErasedType(rawType: String): String {
    var text = rawType.trim()
    if (text.startsWith('[')) {
        return decodeJvmArrayDescriptor(text)
    }
    var arrayDims = 0
    if (text.endsWith("...")) {
        text = text.removeSuffix("...").trimEnd()
        arrayDims++
    }
    while (text.endsWith("[]")) {
        text = text.removeSuffix("[]").trimEnd()
        arrayDims++
    }
    val withoutGenerics = text.substringBefore('<').trim()
    val simple = withoutGenerics.substringAfterLast('.').substringAfterLast('$')
    return simple + "[]".repeat(arrayDims)
}

internal fun extractTypeJavadoc(classDecl: TypeDeclaration<*>): Documentation {
    val javadocComment = classDecl.comment.orElse(null) as? JavadocComment
        ?: return Documentation()
    return parseJavadocComment(javadocComment)
}

internal fun parseJavadocComment(javadocComment: JavadocComment): Documentation = try {
    val javadoc = javadocComment.parse()
    val description = javadoc.description.toText().trim()
    val summary = extractFirstSentence(description)

    val params = javadoc.blockTags
        .filter { it.tagName == "param" && it.name.isPresent }
        .associate { tag -> tag.name.get() to tag.content.toText().trim() }

    val returnDoc = javadoc.blockTags
        .firstOrNull { it.tagName == "return" }
        ?.content?.toText()?.trim().orEmpty()

    val throwsDocs = javadoc.blockTags
        .filter { (it.tagName == "throws" || it.tagName == "exception") && it.name.isPresent }
        .associate { tag -> tag.name.get() to tag.content.toText().trim() }

    val since = javadoc.blockTags
        .firstOrNull { it.tagName == "since" }
        ?.content?.toText()?.trim().orEmpty()

    val seeAlso = javadoc.blockTags
        .filter { it.tagName == "see" }
        .map { it.content.toText().trim() }

    val author = javadoc.blockTags
        .filter { it.tagName == "author" }
        .joinToString(", ") { it.content.toText().trim() }

    val deprecated = javadoc.blockTags
        .firstOrNull { it.tagName == "deprecated" }
        ?.content?.toText()?.trim().orEmpty()

    Documentation(
        summary = summary,
        description = description,
        params = params,
        returnDoc = returnDoc,
        throws = throwsDocs,
        since = since,
        author = author,
        deprecated = deprecated,
        see = seeAlso,
    )
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
    // JavaParser Javadoc parser boundary: fall back to raw comment text on malformed Javadoc
    logger.debug { "Failed to parse Javadoc: ${e.message}" }
    val rawText = javadocComment.content.trim()
    Documentation(
        summary = extractFirstSentence(rawText),
        description = rawText,
    )
}

private data class JavaTypeNames(val binaryName: String, val sourceName: String)

private fun javaTypeNames(declaration: TypeDeclaration<*>, checkCancelled: () -> Unit): JavaTypeNames? {
    val owners = mutableListOf<String>()
    var current = declaration
    while (true) {
        checkCancelled()
        owners.add(current.nameAsString)
        when (val parent = current.parentNode.orElse(null)) {
            is TypeDeclaration<*> -> current = parent
            is CompilationUnit -> break
            else -> return null
        }
    }
    val outerToInner = owners.asReversed()
    return JavaTypeNames(outerToInner.joinToString("$"), outerToInner.joinToString("."))
}

private fun stripDocumentationMarkup(text: String): String = buildString(text.length) {
    var offset = 0
    var htmlCanClose = true
    var inlineCanClose = true
    while (offset < text.length) {
        val isHtmlOpening = htmlCanClose && text[offset] == '<'
        val htmlEnd = if (isHtmlOpening) text.indexOf('>', offset + 1) else -1
        if (isHtmlOpening && htmlEnd < 0) htmlCanClose = false
        val isInlineOpening = inlineCanClose && text.startsWith("{@", offset)
        val inlineEnd = if (isInlineOpening) text.indexOf('}', offset + 2) else -1
        if (isInlineOpening && inlineEnd < 0) inlineCanClose = false
        when {
            htmlEnd > offset + 1 -> {
                append(' ')
                offset = htmlEnd + 1
            }
            inlineEnd > offset + 2 -> offset = inlineEnd + 1
            else -> append(text[offset++])
        }
    }
}

private fun extractFirstSentence(text: String): String {
    if (text.isBlank()) return ""
    val cleanText = stripDocumentationMarkup(text)
        .replace(WHITESPACE_RUN, " ")
        .trim()
    val sentenceEnd = cleanText.indexOfFirst { it == '.' || it == '!' || it == '?' }
    return if (sentenceEnd > 0 && sentenceEnd < cleanText.length - 1) {
        cleanText.substring(0, sentenceEnd + 1).trim()
    } else {
        cleanText.take(DOC_FALLBACK_LENGTH).trim()
    }
}
