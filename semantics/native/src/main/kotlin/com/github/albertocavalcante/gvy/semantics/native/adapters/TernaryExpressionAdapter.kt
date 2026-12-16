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

/** `cond ? a : b` has the least upper bound of its branches; `a ?: b` is the same node with `a` as the first. */
object TernaryExpressionAdapter : TypeCalculator<TernaryExpression> {
    override val nodeType: KClass<TernaryExpression> = TernaryExpression::class
    override val priority: Int = NativeCalculators.SCOPE_AWARE_PRIORITY

    override fun calculate(node: TernaryExpression, context: TypeContext): SemanticType =
        TypeLub.lub(context.calculateType(node.trueExpression), context.calculateType(node.falseExpression))
}
