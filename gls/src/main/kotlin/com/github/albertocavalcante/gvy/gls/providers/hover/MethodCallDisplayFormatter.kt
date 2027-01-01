// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.gvy.gls.providers.hover.model.BadgeTone
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverSymbolKind
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceHeader
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceTag
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SignatureBlock
import com.github.albertocavalcante.gvy.gls.providers.hover.model.withDocumentation
import com.github.albertocavalcante.gvy.semantics.native.displayName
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
    ): HoverModel {
        val methodTarget = node.methodTarget ?: node.getNodeMetaData<Any>("targetMethod") as? MethodNode
        val metadata = methodTarget?.toHoverMetadata()
            ?: methodCallMetadataResolver?.resolveMethodCall(node, moduleNode, model)

        if (metadata != null) {
            val container = metadata.declaringClass.takeUnless { it.isBlank() || it == "unknown" }
            val tags = if (metadata.isExtension) {
                listOf(ProvenanceTag("GDK", BadgeTone.ORIGIN_PILL))
            } else {
                emptyList()
            }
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

        val methodName = node.displayMethodName()
        val receiver = node.displayReceiver()
        val arguments = node.displayArguments()
        val callOperator = node.displayCallOperator()
        val callSignature = buildString {
            if (!node.isImplicitThis) {
                append(receiver)
                append(callOperator)
            }
            append(methodName)
            append("(")
            append(arguments)
            append(")")
        }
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
        )
    }

    fun renderConstructorCallExpression(node: ConstructorCallExpression, model: GroovyAstModel?): HoverModel {
        val constructed = node.constructedClass(model)
        val className = constructed.displayName()
        val arguments = displayConstructorArguments(node)
        val callee = when {
            node.isSuperCall -> "super"
            node.isThisCall -> "this"
            else -> className
        }
        val container = if (node.isSuperCall || node.isThisCall) {
            constructed.ownerContainerName()
        } else {
            constructed.packageName?.takeIf { it.isNotBlank() }
        }
        val tags = listOfNotNull(
            ProvenanceTag("super constructor", BadgeTone.MUTED).takeIf { node.isSuperCall },
            ProvenanceTag("this constructor", BadgeTone.MUTED).takeIf { node.isThisCall },
            ProvenanceTag("anonymous class", BadgeTone.MUTED).takeIf { node.isUsingAnonymousInnerClass },
        )
        val provenance = if (container != null || tags.isNotEmpty()) {
            ProvenanceHeader(container = container, tags = tags)
        } else {
            null
        }
        return HoverModel(
            kind = HoverSymbolKind.CONSTRUCTOR,
            provenance = provenance,
            signature = SignatureBlock(code = "$callee($arguments)"),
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
