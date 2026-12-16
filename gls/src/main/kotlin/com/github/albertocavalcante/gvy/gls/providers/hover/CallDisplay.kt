// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.semantics.native.displayName
import org.codehaus.groovy.ast.expr.AttributeExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression

/**
 * A call, a member access or a class reference as source writes it, or null for any other expression. Groovy's own
 * text for these adds an implicit `this.`, drops the quotes of string arguments and writes `*?.` for a spread.
 */
internal fun Expression.displayCallOrMember(): String? = when (this) {
    is MethodCallExpression -> {
        val receiver = if (isImplicitThis) {
            ""
        } else {
            objectExpression.displayArgument() +
                accessOperator(isSpreadSafe, isSafe)
        }
        val name = methodAsString ?: method.displayArgument()
        "$receiver$name(${arguments.displayArgumentList()})"
    }
    is StaticMethodCallExpression -> "${ownerType.displayName()}.$method(${arguments.displayArgumentList()})"
    is ConstructorCallExpression -> {
        val callee = when {
            isSuperCall -> "super"
            isThisCall -> "this"
            else -> "new ${type.displayName()}"
        }
        "$callee(${arguments.displayArgumentList()})"
    }
    // An attribute access is a property access that reads the field itself.
    is PropertyExpression -> {
        val operator = accessOperator(isSpreadSafe, isSafe) + if (this is AttributeExpression) "@" else ""
        objectExpression.displayArgument() + operator + (propertyAsString ?: property.displayArgument())
    }
    is ClassExpression -> type.displayName()
    else -> null
}

private fun accessOperator(spread: Boolean, safe: Boolean): String = when {
    spread -> "*."
    safe -> "?."
    else -> "."
}

/** The arguments of a call, without its parentheses. */
private fun Expression.displayArgumentList(): String =
    if (this is TupleExpression) expressions.joinToString(", ") { it.displayArgument() } else displayArgument()
