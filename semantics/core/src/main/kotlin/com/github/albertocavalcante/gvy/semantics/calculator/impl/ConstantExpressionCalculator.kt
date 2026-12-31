// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.calculator.impl

import arrow.core.left
import arrow.core.right
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.TypeConstants
import com.github.albertocavalcante.gvy.semantics.calculator.TypeCalculator
import com.github.albertocavalcante.gvy.semantics.calculator.TypeContext
import com.github.albertocavalcante.gvy.semantics.calculator.TypeInferenceError
import com.github.albertocavalcante.gvy.semantics.calculator.TypeResult
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.math.BigDecimal
import java.math.BigInteger
import kotlin.reflect.KClass

/**
 * Calculates types for constant/literal expressions.
 *
 * Works with any node that has a 'value' property (like ConstantExpression).
 */
class ConstantExpressionCalculator : TypeCalculator<Any> {

    override val nodeType: KClass<Any> = Any::class

    override fun calculate(node: Any, context: TypeContext): SemanticType? = calculateResult(node, context).getOrNull()

    override fun calculateResult(node: Any, context: TypeContext): TypeResult =
        when (val result = readValueProperty(node)) {
            ValuePropertyResult.Missing -> TypeInferenceError.UnsupportedNode(
                nodeType = node::class.simpleName ?: "unknown (no value property)",
            ).left()
            is ValuePropertyResult.Present -> {
                val type = result.value?.let(::typeForValue) ?: SemanticType.Null
                type.right()
            }
        }

    private fun typeForValue(value: Any): SemanticType = when (value) {
        is Boolean -> TypeConstants.BOOLEAN
        is Byte -> TypeConstants.BYTE
        is Char -> TypeConstants.CHAR
        is Short -> TypeConstants.SHORT
        is Int -> TypeConstants.INT
        is Long -> TypeConstants.LONG
        is Float -> TypeConstants.FLOAT
        is Double -> TypeConstants.DOUBLE
        is String -> TypeConstants.STRING
        is BigDecimal -> TypeConstants.BIG_DECIMAL
        is BigInteger -> TypeConstants.BIG_INTEGER
        else -> SemanticType.Known(value.javaClass.name, emptyList())
    }

    private sealed class ValuePropertyResult {
        object Missing : ValuePropertyResult()
        data class Present(val value: Any?) : ValuePropertyResult()
    }

    private sealed interface ValueAccessor {
        data object Missing : ValueAccessor
        data class Getter(val method: Method) : ValueAccessor
        data class FieldAccess(val field: Field) : ValueAccessor
    }

    private fun readValueProperty(node: Any): ValuePropertyResult {
        val accessor: ValueAccessor = accessorCache.get(node.javaClass)
        val valueResult = when (accessor) {
            ValueAccessor.Missing -> return ValuePropertyResult.Missing
            is ValueAccessor.Getter -> runCatching { accessor.method.invoke(node) }
            is ValueAccessor.FieldAccess -> runCatching { accessor.field.get(node) }
        }
        return if (valueResult.isFailure) {
            ValuePropertyResult.Missing
        } else {
            ValuePropertyResult.Present(valueResult.getOrNull())
        }
    }

    private companion object {
        private val accessorCache = object : ClassValue<ValueAccessor>() {
            override fun computeValue(type: Class<*>): ValueAccessor {
                val getter = runCatching { type.getMethod("getValue") }.getOrNull()
                if (getter != null) return ValueAccessor.Getter(getter)
                val field = runCatching {
                    type.getDeclaredField("value").apply { isAccessible = true }
                }.getOrNull()
                return if (field != null) ValueAccessor.FieldAccess(field) else ValueAccessor.Missing
            }
        }
    }
}
