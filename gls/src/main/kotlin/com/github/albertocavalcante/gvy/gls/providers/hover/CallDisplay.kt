// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.semantics.native.displayName
import com.github.albertocavalcante.gvy.semantics.native.displayNameWithArguments
import org.codehaus.groovy.ast.expr.AttributeExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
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
        val receiver = if (isImplicitThis) "" else objectExpression.displayArgument() + accessOperator(this)
        "$receiver${method.displayMemberName()}(${arguments.displayArgumentList()})"
    }
    is StaticMethodCallExpression -> "${ownerType.displayName()}.$method(${arguments.displayArgumentList()})"
    is ConstructorCallExpression -> {
        val callee = when {
            isSuperCall -> "super"
            isThisCall -> "this"
            else -> "new ${type.displayNameWithArguments()}"
        }
        "$callee(${arguments.displayArgumentList()})"
    }
    // An attribute access is a property access that reads the field itself.
    is PropertyExpression -> {
        val attribute = if (this is AttributeExpression) "@" else ""
        val receiver = if (isImplicitThis) "" else objectExpression.displayArgument() + accessOperator(this) + attribute
        receiver + property.displayMemberName()
    }
    is ClassExpression -> type.displayName()
    else -> null
}

/** A spread reads `*.` although the parser also marks it safe. */
private fun accessOperator(access: Expression): String {
    val spread = (access as? MethodCallExpression)?.isSpreadSafe ?: (access as? PropertyExpression)?.isSpreadSafe
    val safe = (access as? MethodCallExpression)?.isSafe ?: (access as? PropertyExpression)?.isSafe
    return when {
        spread == true -> "*."
        safe == true -> "?."
        else -> "."
    }
}

/** A method or property name: bare when it is an identifier, quoted when it is not (`dog.'my-prop'`). */
private fun Expression.displayMemberName(): String {
    val name = (this as? ConstantExpression)?.value as? String ?: return displayArgument()
    val bare =
        name.isNotEmpty() && Character.isJavaIdentifierStart(name[0]) && name.all(Character::isJavaIdentifierPart)
    return if (bare) name else displayArgument()
}

/** The arguments of a call, without its parentheses. */
private fun Expression.displayArgumentList(): String =
    if (this is TupleExpression) expressions.joinToString(", ") { it.displayArgument() } else displayArgument()
