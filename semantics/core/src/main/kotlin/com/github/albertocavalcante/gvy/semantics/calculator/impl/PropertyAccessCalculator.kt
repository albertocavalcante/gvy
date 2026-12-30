// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.calculator.impl

import arrow.core.flatMap
import arrow.core.left
import arrow.core.right
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.calculator.ReflectionAccess
import com.github.albertocavalcante.gvy.semantics.calculator.TypeCalculator
import com.github.albertocavalcante.gvy.semantics.calculator.TypeContext
import com.github.albertocavalcante.gvy.semantics.calculator.TypeInferenceError
import com.github.albertocavalcante.gvy.semantics.calculator.TypeResult
import kotlin.reflect.KClass

/**
 * Calculates types for property access expressions.
 *
 * e.g. obj.prop -> queries context.getFieldType
 */
class PropertyAccessCalculator : TypeCalculator<Any> {

    override val nodeType: KClass<Any> = Any::class

    override fun calculate(node: Any, context: TypeContext): SemanticType? = calculateResult(node, context).getOrNull()

    override fun calculateResult(node: Any, context: TypeContext): TypeResult {
        val receiver =
            ReflectionAccess.getProperty(node, "objectExpression") ?: ReflectionAccess.getProperty(node, "receiver")
        val property =
            ReflectionAccess.getProperty(node, "property")
                ?: ReflectionAccess.getProperty(node, "propertyExpression")
                ?: return TypeInferenceError.UnsupportedNode(
                    nodeType = "${node::class.simpleName ?: "unknown"} (missing property)",
                ).left()

        val receiverTypeResult = if (receiver != null) {
            context.calculateTypeResult(receiver)
        } else {
            SemanticType.Unknown("Implicit receiver").right()
        }

        // TODO(#1585): Unqualified property accesses have no receiver node, so the receiver type stays Unknown and the
        //   result is an error. Resolving the implicit receiver (this/owner/delegate) is not implemented yet.
        //   See: https://github.com/albertocavalcante/gvy/issues/1585

        return receiverTypeResult.flatMap { receiverType ->
            val propertyName = getPropertyName(property)
            if (propertyName != null) {
                context.getFieldTypeResult(receiverType, propertyName)
            } else {
                TypeInferenceError.UnsupportedNode(
                    nodeType = "${node::class.simpleName ?: "unknown"} (missing property name)",
                ).left()
            }
        }
    }

    private fun getPropertyName(property: Any): String? {
        // ConstantExpression(value="length") -> "length"
        val fromGetterOrField = ReflectionAccess.getStringFromGetterOrField(property, "getValue", "value")

        // Test doubles may model the property name directly as a String.
        return fromGetterOrField ?: (property as? String)
    }
}
