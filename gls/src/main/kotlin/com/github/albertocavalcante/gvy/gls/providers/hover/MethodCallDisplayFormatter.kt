// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.groovylsp.markdown.dsl.MarkdownBuilder
import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.gvy.semantics.native.displayName
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.GStringExpression
import org.codehaus.groovy.ast.expr.MapEntryExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.NamedArgumentListExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression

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

        section("Method Call") {
            code("groovy") { signature }
            keyValue(
                "Method" to methodName,
                "Receiver" to receiver,
                "Arguments" to arguments.ifBlank { "none" },
            )

            val methodTarget = node.methodTarget ?: node.getNodeMetaData<Any>("targetMethod") as? MethodNode
            val metadata = methodTarget?.toHoverMetadata()
                ?: methodCallMetadataResolver?.resolveMethodCall(node, moduleNode, model)
            if (metadata != null) {
                markdown("**Resolved Target**")
                code("groovy") { metadata.signature }
                keyValue("Owner" to metadata.declaringClass)
                metadata.documentation?.takeIf { it.isNotBlank() }?.let { markdown(it) }
            }
        }
    }

    fun MarkdownBuilder.renderConstructorCallExpression(node: ConstructorCallExpression) {
        val className = node.type.displayName()
        val arguments = displayConstructorArguments(node)

        val signature = buildString {
            append("new ")
            append(className)
            append("(")
            append(arguments)
            append(")")
        }

        section("Constructor Call") {
            code("groovy") { signature }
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
            val fullClassName = node.type.name
            if (fullClassName != className) {
                keyValue("Full Name" to fullClassName)
            }
        }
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

    /** The expression as it would be written in source: a string keeps its quotes. */
    fun Expression.displayArgument(): String = when (this) {
        is ConstantExpression -> displayConstant()
        is GStringExpression -> "\"$text\""
        is VariableExpression -> name
        is ClosureExpression -> "{ ... }"
        is NamedArgumentListExpression -> mapEntryExpressions.joinToString(", ") { it.displayNamedArgument() }
        is MapExpression -> mapEntryExpressions.joinToString(", ", "[", "]") {
            it.displayNamedArgument()
        }.replace("[]", "[:]")
        else -> text.takeIf { it.isNotBlank() } ?: toString()
    }

    fun MapEntryExpression.displayNamedArgument(): String {
        // A named argument's key is written bare (`side: 2`).
        val key = (keyExpression as? ConstantExpression)?.text ?: keyExpression.displayArgument()
        val value = valueExpression.displayArgument()
        return "$key: $value"
    }

    private fun ConstantExpression.displayConstant(): String = when (val constant = value) {
        is String -> "'${constant.escapedForSingleQuotes()}'"
        else -> text
    }

    private fun String.escapedForSingleQuotes(): String = buildString(length) {
        for (character in this@escapedForSingleQuotes) {
            when (character) {
                '\\' -> append("\\\\")
                '\'' -> append("\\'")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(character)
            }
        }
    }
}
