// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.gvy.semantics.SemanticType
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.SpreadExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression

/**
 * Returns every [VariableExpression] declared on the left-hand side of this declaration.
 *
 * Handles single declarations (`def x = 1`), tuple destructuring (`def (a, b) = [1, 2]`),
 * nested tuples, and empty or malformed left-hand expressions safely without relying on
 * [DeclarationExpression.getVariableExpression].
 */
fun DeclarationExpression.declaredVariables(): List<VariableExpression> = leftExpression.collectDeclaredVariables()

/**
 * Pairs each declared variable of a multiple-assignment declaration with its resolved [SemanticType].
 *
 * Explicitly typed variables use their declared type. Dynamically typed variables infer their type
 * from the matching positional element when the left-hand side is a flat [TupleExpression] and the
 * right-hand side is a [ListExpression], stopping at the first [SpreadExpression] because runtime
 * spread expansion shifts subsequent indices; otherwise they resolve to [SemanticType.Dynamic].
 */
internal fun DeclarationExpression.destructuredVariableTypes(
    context: NativeTypeContext,
): List<Pair<VariableExpression, SemanticType>> {
    // A spread element expands to an unknown number of runtime items, invalidating later indices.
    val positionalRhsPrefix = (rightExpression as? ListExpression)
        ?.expressions
        .orEmpty()
        .takeWhile { it !is SpreadExpression }
    val topLevelTuple = leftExpression as? TupleExpression
    val tupleElements = topLevelTuple?.expressions.orEmpty()
    val isFlatTuple = topLevelTuple != null && tupleElements.none { it is TupleExpression }

    if (isFlatTuple) {
        return tupleElements.mapIndexedNotNull { index, expr ->
            val variable = expr as? VariableExpression ?: return@mapIndexedNotNull null
            val type = destructuredVariableType(variable, positionalRhsPrefix.getOrNull(index), context)
            variable to type
        }
    }

    return declaredVariables().map { variable ->
        variable to destructuredVariableType(variable, initializer = null, context = context)
    }
}

private fun destructuredVariableType(
    variable: VariableExpression,
    initializer: Expression?,
    context: NativeTypeContext,
): SemanticType = when {
    !variable.isDynamicTyped -> NativeTypeContext.fromClassNode(variable.originType)
    initializer != null -> context.calculateType(initializer)
    else -> SemanticType.Dynamic("destructured variable: ${variable.name}")
}

private fun Expression?.collectDeclaredVariables(): List<VariableExpression> = when (this) {
    is VariableExpression -> listOf(this)
    is TupleExpression -> expressions.orEmpty().flatMap { it.collectDeclaredVariables() }
    else -> emptyList()
}
