// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.groovylsp.markdown.dsl.MarkdownBuilder
import com.github.albertocavalcante.groovylsp.markdown.dsl.markdown
import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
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
 * Provides display formatting for method calls and constructor calls.
 */
internal object MethodCallDisplayFormatter {

    fun MarkdownBuilder.renderMethodCallExpression(
        node: MethodCallExpression,
        moduleNode: ModuleNode?,
        methodCallMetadataResolver: MethodCallMetadataResolver?,
        model: GroovyAstModel?,
    ) {
        val methodName = node.displayMethodName()
        val receiver = node.displayReceiver()
        val arguments = node.displayArguments()
        val callOperator = node.displayCallOperator()

        val signature = buildString {
            if (!node.isImplicitThis) {
                append(receiver)
                append(callOperator)
            }
            append(methodName)
            append("(")
            append(arguments)
            append(")")
        }

        val methodTarget = node.methodTarget ?: node.getNodeMetaData<Any>("targetMethod") as? MethodNode
        val metadata = methodTarget?.toHoverMetadata()
            ?: methodCallMetadataResolver?.resolveMethodCall(node, moduleNode, model)

        val card = markdown {
            section("Method Call") {
                code("groovy") { signature }
                keyValue(
                    listOfNotNull(
                        "Method" to methodName,
                        "Receiver" to receiver,
                        "Arguments" to arguments.ifBlank { "none" },
                        metadata?.let { "Owner" to it.declaringClass },
                    ),
                )
            }
        }
        // A call whose target resolved is described by that target first, as a property access is.
        markdown(metadata?.let { leadWithDeclaration(it.signature, it.documentation.orEmpty(), card) } ?: card)
    }

    fun MarkdownBuilder.renderConstructorCallExpression(node: ConstructorCallExpression, model: GroovyAstModel?) {
        val constructed = node.constructedClass(model)
        val className = constructed.displayName()
        val arguments = displayConstructorArguments(node)
        val callee = when {
            node.isSuperCall -> "super"
            node.isThisCall -> "this"
            else -> "new $className"
        }

        section("Constructor Call") {
            code("groovy") { "$callee($arguments)" }
            keyValue(
                "Class" to className,
                "Arguments" to arguments.ifBlank { "none" },
            )

            // Show if it's a special call (this() or super())
            if (node.isSuperCall) {
                keyValue("Type" to "super() call")
            } else if (node.isThisCall) {
                keyValue("Type" to "this() call")
            }

            // Show full class name if different from simple name
            val fullClassName = constructed.name
            if (fullClassName != className) {
                keyValue("Full Name" to fullClassName)
            }
        }
    }

    /**
     * The class whose constructor runs. `super(...)` and `this(...)` carry a marker type that reads as `Object`;
     * they construct the enclosing class's superclass and the enclosing class.
     */
    private fun ConstructorCallExpression.constructedClass(model: GroovyAstModel?): ClassNode {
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
        isSafe -> "?."
        isSpreadSafe -> "*."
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
