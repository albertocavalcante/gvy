// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native.adapters

import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.calculator.TypeCalculator
import com.github.albertocavalcante.gvy.semantics.calculator.TypeContext
import com.github.albertocavalcante.gvy.semantics.native.NativeCalculators
import com.github.albertocavalcante.gvy.semantics.native.NativeTypeContext
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.EmptyExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import kotlin.reflect.KClass

/**
 * Calculator for DeclarationExpression nodes.
 * Infers type from RHS and registers in scope.
 */
object DeclarationExpressionAdapter : TypeCalculator<DeclarationExpression> {

    override val nodeType: KClass<DeclarationExpression> = DeclarationExpression::class
    override val priority: Int = NativeCalculators.SCOPE_AWARE_PRIORITY

    override fun calculate(node: DeclarationExpression, context: TypeContext): SemanticType? {
        val leftExpr = node.leftExpression
        val rightExpr = node.rightExpression

        // Preserve explicit types including explicit `Object`, while still inferring for `def`.
        val declaredType = leftExpr.type
        val isDynamic = (leftExpr as? VariableExpression)?.isDynamicTyped == true ||
            declaredType == null ||
            declaredType == ClassHelper.dynamicType()
        if (!isDynamic) {
            return NativeTypeContext.fromClassNode(declaredType)
        }

        // Uninitialized dynamic declarations like `def x` have no RHS value to infer from.
        if (rightExpr is EmptyExpression) {
            return SemanticType.Dynamic()
        }

        // Otherwise infer from RHS
        return context.calculateType(rightExpr)
    }
}
