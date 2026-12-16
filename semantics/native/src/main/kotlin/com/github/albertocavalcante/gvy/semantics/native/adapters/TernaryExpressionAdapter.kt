// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native.adapters

import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.TypeLub
import com.github.albertocavalcante.gvy.semantics.calculator.TypeCalculator
import com.github.albertocavalcante.gvy.semantics.calculator.TypeContext
import com.github.albertocavalcante.gvy.semantics.native.NativeCalculators
import org.codehaus.groovy.ast.expr.TernaryExpression
import kotlin.reflect.KClass

/**
 * `cond ? a : b` has the least upper bound of its branches. `a ?: b` is a subclass of the same node, with `a` as the
 * first branch, so it is typed here too. A branch that cannot be typed leaves the whole expression untyped: the
 * bound of an unknown type and anything else is not `Object`, it is not known.
 */
object TernaryExpressionAdapter : TypeCalculator<TernaryExpression> {
    override val nodeType: KClass<TernaryExpression> = TernaryExpression::class
    override val priority: Int = NativeCalculators.SCOPE_AWARE_PRIORITY

    override fun calculate(node: TernaryExpression, context: TypeContext): SemanticType {
        val branches = listOf(context.calculateType(node.trueExpression), context.calculateType(node.falseExpression))
        val untyped = branches.firstOrNull { it is SemanticType.Unknown || it is SemanticType.Dynamic }
        return untyped ?: TypeLub.lub(branches)
    }
}
