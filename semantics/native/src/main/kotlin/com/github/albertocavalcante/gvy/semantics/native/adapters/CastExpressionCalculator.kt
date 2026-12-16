// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native.adapters

import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.calculator.TypeCalculator
import com.github.albertocavalcante.gvy.semantics.calculator.TypeContext
import com.github.albertocavalcante.gvy.semantics.native.NativeCalculators
import com.github.albertocavalcante.gvy.semantics.native.NativeTypeContext
import org.codehaus.groovy.ast.expr.CastExpression
import kotlin.reflect.KClass

/** A cast `(Lib) x` and a coercion `x as Lib` both have the type that is written. */
object CastExpressionCalculator : TypeCalculator<CastExpression> {
    override val nodeType: KClass<CastExpression> = CastExpression::class
    override val priority: Int = NativeCalculators.SCOPE_AWARE_PRIORITY

    override fun calculate(node: CastExpression, context: TypeContext): SemanticType? =
        NativeTypeContext.fromClassNode(node.type)
}
