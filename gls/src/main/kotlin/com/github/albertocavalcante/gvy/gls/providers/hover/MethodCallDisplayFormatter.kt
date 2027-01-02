// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.setsProperties
import com.github.albertocavalcante.gvy.gls.providers.hover.model.BadgeTone
import com.github.albertocavalcante.gvy.gls.providers.hover.model.CodeFence
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverSymbolKind
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceHeader
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceTag
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SemanticNote
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SignatureBlock
import com.github.albertocavalcante.gvy.gls.providers.hover.model.withDocumentation
import com.github.albertocavalcante.gvy.gls.services.reflectSafely
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import com.github.albertocavalcante.gvy.semantics.native.constructorContextHeader
import com.github.albertocavalcante.gvy.semantics.native.detectCompositeTraitExpression
import com.github.albertocavalcante.gvy.semantics.native.displayName
import com.github.albertocavalcante.gvy.semantics.native.extractConstructorCallArguments
import com.github.albertocavalcante.gvy.semantics.native.formatConstructorSignature
import com.github.albertocavalcante.gvy.semantics.native.hasExplicitMapConstructor
import com.github.albertocavalcante.gvy.semantics.native.resolveMapConstructorProperties
import com.github.albertocavalcante.gvy.semantics.native.visibleConstructors
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression

/**
 * Builds structured [HoverModel] cards for method calls and constructor calls.
 */
internal object MethodCallDisplayFormatter {

    fun renderMethodCallExpression(
        node: MethodCallExpression,
        moduleNode: ModuleNode?,
        methodCallMetadataResolver: MethodCallMetadataResolver?,
        model: GroovyAstModel?,
        semantics: GroovySemantics? = null,
    ): HoverModel {
        if (semantics != null) {
            detectCompositeTraitExpression(
                node = node,
                resolveReceiverClass = { expr ->
                    resolveBaseReceiverClassForTrait(
                        expr,
                        moduleNode,
                        semantics,
                        methodCallMetadataResolver?.let { it::loadClassFileNode },
                    )
                },
            ) { expr ->
                resolveBaseExprTypeForTrait(expr, moduleNode, semantics)
            }?.let { return ExpressionNodeRenderer.renderCompositeTraitCard(it) }
        }

        val methodTarget = node.methodTarget ?: node.getNodeMetaData<Any>("targetMethod") as? MethodNode
        val metadata = methodCallMetadataResolver?.resolveMethodCall(node, moduleNode, model)
            ?: methodTarget?.toHoverMetadata()
        if (metadata != null) {
            return buildResolvedMethodCallModel(metadata)
        }

        val receiver = node.displayReceiver()
        val callSignature = formatDynamicCallSignature(node, receiver)
        val candidateResolution = methodCallMetadataResolver?.resolveCandidateSignatures(node, moduleNode, model)
        val receiverContainer = if (node.isImplicitThis) {
            null
        } else {
            receiver.takeUnless { it == "this" || it.isBlank() }
        }
        return HoverModel(
            kind = HoverSymbolKind.METHOD,
            provenance = ProvenanceHeader(
                container = receiverContainer,
                tags = listOf(ProvenanceTag("dynamic", BadgeTone.WARNING)),
            ),
            signature = SignatureBlock(code = callSignature),
            semanticNotes = buildCandidateNotes(candidateResolution),
        )
    }

    fun renderConstructorCallExpression(
        node: ConstructorCallExpression,
        model: GroovyAstModel?,
        lookupBinaryClass: ((String) -> ClassNode?)? = null,
    ): HoverModel {
        val enclosing = enclosingClassOf(node, model)
        val constructed = node.constructedClass(model)
        val resolvedOwner = resolveConstructorOwner(constructed, lookupBinaryClass)
        val isMapConstructor = node.setsProperties() && !hasExplicitMapConstructor(resolvedOwner)
        val callSiteType = resolveConstructorCallSiteType(node, constructed, enclosing)
        val resolvedCtor = if (!isMapConstructor) resolveTargetConstructor(node, resolvedOwner, enclosing) else null

        val signatureCode = formatConstructorCallCode(node, constructed, resolvedCtor, callSiteType)
        val contextHeader = constructorContextHeader(
            constructed = resolvedOwner,
            enclosing = enclosing,
            isSuperCall = node.isSuperCall,
            isThisCall = node.isThisCall,
            isAnonymous = node.isUsingAnonymousInnerClass,
        )
        return HoverModel(
            kind = HoverSymbolKind.CONSTRUCTOR,
            provenance = buildConstructorProvenance(node, constructed),
            signature = SignatureBlock(code = signatureCode, contextHeaderLine = contextHeader),
            semanticNotes = if (isMapConstructor) buildMapConstructorNotes(resolvedOwner, node) else emptyList(),
        )
    }

    /**
     * Resolves the constructed class and positional argument count for a constructor call expression.
     *
     * Returns null for Groovy named-argument constructor calls (`new Random(seed: 1L)` backed by
     * `NamedArgumentListExpression`), while preserving explicit positional `Map` arguments (`new HashMap([a: 1])`).
     */
    fun constructorCallTarget(node: ConstructorCallExpression, model: GroovyAstModel?): Pair<ClassNode, Int?>? {
        val constructed = node.constructedClass(model).redirect()
        val arity = when (val args = node.arguments) {
            is MapExpression -> if (isNamedArgumentList(args)) return null else 1
            is TupleExpression -> {
                if (args.expressions.size == 1 && isNamedArgumentList(args.expressions.first())) return null
                args.expressions.size
            }
            else -> null
        }
        return constructed to arity
    }

    private fun isNamedArgumentList(expr: Any?): Boolean =
        expr is MapExpression && expr.javaClass.simpleName == "NamedArgumentListExpression"

    /**
     * The class whose constructor runs. `super(...)` and `this(...)` carry a marker type that reads as `Object`;
     * they construct the enclosing class's superclass and the enclosing class.
     */
    private fun ConstructorCallExpression.constructedClass(model: GroovyAstModel?): ClassNode {
        if (isUsingAnonymousInnerClass) {
            return type.unresolvedSuperClass?.takeIf { it.name != "java.lang.Object" }
                ?: type.interfaces.firstOrNull()
                ?: type
        }
        if (!isSpecialCall) return type
        val enclosing = generateSequence(model?.getParent(this)) { model?.getParent(it) }
            .filterIsInstance<ClassNode>()
            .firstOrNull() ?: return type
        return if (isSuperCall) enclosing.unresolvedSuperClass ?: type else enclosing
    }

    fun displayConstructorArguments(node: ConstructorCallExpression): String {
        val arguments = node.arguments
        return when (arguments) {
            is ArgumentListExpression -> arguments.expressions.map { it.displayArgument() }
            is TupleExpression -> arguments.expressions.map { it.displayArgument() }
            is MapExpression -> arguments.mapEntryExpressions.map { it.displayNamedArgument() }
            else -> listOf(arguments.text.takeIf { it.isNotBlank() } ?: "")
        }.filter { it.isNotBlank() }.joinToString(", ")
    }

    fun MethodCallExpression.displayMethodName(): String =
        methodAsString ?: method.text.takeUnless { it.isNullOrBlank() } ?: "<dynamic>"

    fun MethodCallExpression.displayReceiver(): String = when {
        isImplicitThis -> "this"
        else -> objectExpression?.displayArgument()?.takeUnless { it.isBlank() } ?: "this"
    }

    fun MethodCallExpression.displayCallOperator(): String = when {
        isSpreadSafe -> "*."
        isSafe -> "?."
        else -> "."
    }

    fun MethodCallExpression.displayArguments(): String {
        val values = when (val expression = arguments) {
            is ArgumentListExpression -> expression.expressions.map { it.displayArgument() }
            is TupleExpression -> expression.expressions.map { it.displayArgument() }
            is MapExpression -> expression.mapEntryExpressions.map { it.displayNamedArgument() }
            else -> listOf(expression.text.takeIf { it.isNotBlank() } ?: "")
        }

        return values.filter { it.isNotBlank() }.joinToString(", ")
    }
}

private val WHITESPACE_RUN = Regex("""\s+""")

private fun buildResolvedMethodCallModel(metadata: MethodCallMetadataResolver.MethodMetadata): HoverModel {
    val container = metadata.declaringClass.takeUnless { it.isBlank() || it == "unknown" }
    val tags = buildList {
        if (metadata.isExtension) add(ProvenanceTag("GDK", BadgeTone.ORIGIN_PILL))
        if (metadata.otherOverloadCount > 0) {
            val label = if (metadata.otherOverloadCount == 1) {
                "+1 overload"
            } else {
                "+${metadata.otherOverloadCount} overloads"
            }
            add(ProvenanceTag(label, BadgeTone.MUTED))
        }
    }.take(ProvenanceHeader.MAX_PROVENANCE_TAGS)
    val provenance = if (container != null || tags.isNotEmpty()) {
        ProvenanceHeader(container = container, tags = tags)
    } else {
        null
    }
    val base = HoverModel(
        kind = if (metadata.isExtension) HoverSymbolKind.EXTENSION_METHOD else HoverSymbolKind.METHOD,
        provenance = provenance,
        signature = SignatureBlock(code = metadata.signature),
    )
    return metadata.documentationModel?.let { base.withDocumentation(it) } ?: base
}

private fun formatDynamicCallSignature(node: MethodCallExpression, receiver: String): String = buildString {
    if (!node.isImplicitThis) {
        append(receiver)
        append(with(MethodCallDisplayFormatter) { node.displayCallOperator() })
    }
    append(with(MethodCallDisplayFormatter) { node.displayMethodName() })
    append("(")
    append(with(MethodCallDisplayFormatter) { node.displayArguments() })
    append(")")
}

private fun buildCandidateNotes(resolution: MethodCallMetadataResolver.CandidateResolution?): List<SemanticNote> {
    if (resolution == null || resolution.signatures.isEmpty()) return emptyList()
    val rendered = resolution.signatures.joinToString("; ") { sig ->
        CodeFence.inlineCode(sig.replace('\n', ' ').replace(WHITESPACE_RUN, " "))
    }
    val remaining = resolution.totalCount - resolution.signatures.size
    val suffix = if (remaining > 0) " (+$remaining more)" else ""
    return listOf(SemanticNote("Candidates", "$rendered$suffix"))
}

private fun resolveConstructorOwner(constructed: ClassNode, lookupBinaryClass: ((String) -> ClassNode?)?): ClassNode {
    val redirected = constructed.redirect()
    val hasLocalCtors = reflectSafely({ "inspecting constructors of ${redirected.name}" }, false) {
        redirected.isPrimaryClassNode || redirected.declaredConstructors.isNotEmpty()
    }
    return if (hasLocalCtors) {
        redirected
    } else {
        reflectSafely({ "loading binary constructor owner ${redirected.name}" }, null) {
            lookupBinaryClass?.invoke(redirected.name)
        } ?: redirected
    }
}

private fun resolveTargetConstructor(
    node: ConstructorCallExpression,
    owner: ClassNode,
    callerClass: ClassNode?,
): MethodNode? = reflectSafely({ "resolving constructor of ${owner.name}" }, null) {
    val candidates = visibleConstructors(
        owner = owner,
        callerClass = callerClass,
        isSuperCall = node.isSuperCall,
        isThisCall = node.isThisCall,
        isAnonymousSubclass = node.isUsingAnonymousInnerClass,
    )
    if (candidates.isEmpty()) return@reflectSafely null
    val arguments = extractConstructorCallArguments(node)
    HoverMethodSelection.select(owner, candidates, arguments).singleOrNull()
}

private fun enclosingClassOf(node: ConstructorCallExpression, model: GroovyAstModel?): ClassNode? =
    generateSequence(model?.getParent(node)) { model?.getParent(it) }
        .filterIsInstance<ClassNode>()
        .firstOrNull()

private fun resolveConstructorCallSiteType(
    node: ConstructorCallExpression,
    constructed: ClassNode,
    enclosing: ClassNode?,
): ClassNode = when {
    node.isUsingAnonymousInnerClass -> constructed
    node.isSuperCall -> enclosing?.unresolvedSuperClass ?: constructed
    node.isThisCall -> enclosing ?: constructed
    else -> node.type
}

private fun formatConstructorCallCode(
    node: ConstructorCallExpression,
    constructed: ClassNode,
    resolvedCtor: MethodNode?,
    callSiteType: ClassNode,
): String {
    if (resolvedCtor != null) {
        return formatConstructorSignature(
            constructor = resolvedCtor,
            callSiteType = callSiteType,
            arguments = extractConstructorCallArguments(node),
            maxLineLength = HOVER_SIGNATURE_MAX_LINE_LENGTH,
        )
    }
    val callee = when {
        node.isSuperCall -> "super"
        node.isThisCall -> "this"
        else -> constructed.displayName()
    }
    return "$callee(${MethodCallDisplayFormatter.displayConstructorArguments(node)})"
}

private fun buildConstructorProvenance(node: ConstructorCallExpression, constructed: ClassNode): ProvenanceHeader? {
    val container = if (node.isSuperCall || node.isThisCall) {
        constructed.ownerContainerName()
    } else {
        constructed.packageName?.takeIf { it.isNotBlank() }
    }
    val tags = listOfNotNull(
        ProvenanceTag("super constructor", BadgeTone.MUTED).takeIf { node.isSuperCall },
        ProvenanceTag("this constructor", BadgeTone.MUTED).takeIf { node.isThisCall },
        ProvenanceTag("anonymous class", BadgeTone.MUTED).takeIf { node.isUsingAnonymousInnerClass },
    ).take(ProvenanceHeader.MAX_PROVENANCE_TAGS)
    return if (container != null || tags.isNotEmpty()) ProvenanceHeader(container, tags) else null
}

private fun buildMapConstructorNotes(resolvedOwner: ClassNode, node: ConstructorCallExpression): List<SemanticNote> =
    reflectSafely({ "resolving map constructor properties of ${resolvedOwner.name}" }, emptyList()) {
        val props = resolveMapConstructorProperties(resolvedOwner, node)
        if (props.isEmpty()) return@reflectSafely emptyList()
        val formatted = props.joinToString(", ") { CodeFence.inlineCode(it) }
        listOf(SemanticNote("Map constructor", "Map-style initialization via properties: $formatted"))
    }
