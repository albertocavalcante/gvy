// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.documentation.formatAnnotationValue
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.GStringExpression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.MapEntryExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.NamedArgumentListExpression
import org.codehaus.groovy.ast.expr.VariableExpression

/**
 * The expression for display. Strings, GStrings, lists, maps, named arguments, calls and member accesses are written
 * as equivalent source (the original quote style and a quoted plain key are not kept); anything else is Groovy's own
 * text for the node, where a nested string has no quotes.
 */
internal fun Expression.displayArgument(): String = when (this) {
    is ConstantExpression -> displayConstant()
    is GStringExpression -> displayGString()
    is VariableExpression -> name
    is ClosureExpression -> "{ ... }"
    is NamedArgumentListExpression -> mapEntryExpressions.joinToString(", ") { it.displayNamedArgument() }
    is MapExpression -> displayMap()
    is ListExpression -> expressions.joinToString(", ", "[", "]") { it.displayArgument() }
    else -> displayCallOrMember() ?: text.takeIf { it.isNotBlank() } ?: toString()
}

/** `key: value`; a key that is not a plain name keeps its quotes, and a computed key its parentheses. */
internal fun MapEntryExpression.displayNamedArgument(): String = "${displayKey()}: ${valueExpression.displayArgument()}"

private fun MapEntryExpression.displayKey(): String {
    val key = keyExpression
    val name = (key as? ConstantExpression)?.value as? String
    return when {
        name != null && name.isBareKey() -> name
        key is ConstantExpression -> key.displayConstant()
        else -> key.displayArgument().let { if (it.startsWith("(") && it.endsWith(")")) it else "($it)" }
    }
}

private fun String.isBareKey(): Boolean =
    isNotEmpty() && Character.isJavaIdentifierStart(first()) && all { Character.isJavaIdentifierPart(it) }

private fun MapExpression.displayMap(): String = if (mapEntryExpressions.isEmpty()) {
    "[:]"
} else {
    mapEntryExpressions.joinToString(", ", "[", "]") { it.displayNamedArgument() }
}

/**
 * Rebuilt from the literal parts and the interpolated values: the parser's own text has the escapes applied and
 * cannot tell a literal `$` from an interpolation.
 */
private fun GStringExpression.displayGString(): String = buildString {
    append('"')
    strings.forEachIndexed { index, part ->
        append(part.text.escapedFor('"').replace("$", "\\$"))
        values.getOrNull(index)?.let { append("\${").append(it.displayArgument()).append('}') }
    }
    append('"')
}

private fun ConstantExpression.displayConstant(): String = when (val constant = value) {
    is String -> "'${constant.escapedFor('\'')}'"
    is Char -> "'${constant.toString().escapedFor('\'')}'"
    else -> formatAnnotationValue(constant) ?: text
}

private fun String.escapedFor(quote: Char): String = buildString(length) {
    for (character in this@escapedFor) {
        when (character) {
            '\\' -> append("\\\\")
            quote -> append('\\').append(quote)
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(character)
        }
    }
}
