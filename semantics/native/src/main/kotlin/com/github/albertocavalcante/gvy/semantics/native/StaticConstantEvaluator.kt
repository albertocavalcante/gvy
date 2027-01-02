// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.BitwiseNegationExpression
import org.codehaus.groovy.ast.expr.CastExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.UnaryMinusExpression
import org.codehaus.groovy.ast.expr.UnaryPlusExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.runtime.FormatHelper
import org.codehaus.groovy.syntax.Types
import java.lang.reflect.Modifier
import java.math.BigDecimal
import java.math.BigInteger
import kotlin.math.abs
import kotlin.math.truncate

private const val ACC_ENUM = 0x4000
private const val SMALL_DECIMAL_MAX = 9L
private const val INT_SHIFT_MASK = 0x1f
private const val LONG_SHIFT_MASK = 0x3f
private const val RADIX_HEX = 16
private const val HEX_ESCAPE_WIDTH = 4
private const val MAX_BIGDECIMAL_PRECISION = 64
private const val MAX_BIGDECIMAL_SCALE_DIFF = 64L
private const val MAX_BIGDECIMAL_OP_SCALE = 1000L
private const val MAX_INTEGRAL_QUOTIENT_DIGITS = 20L
private const val MAX_PLAIN_DECIMAL_LENGTH = 32L
private const val MAX_SCIENTIFIC_DECIMAL_LENGTH = 40
private const val MAX_BIGINTEGER_BITS = 256

private val BITWISE_OPS = setOf(
    Types.BITWISE_AND,
    Types.BITWISE_OR,
    Types.BITWISE_XOR,
    Types.LEFT_SHIFT,
    Types.RIGHT_SHIFT,
    Types.RIGHT_SHIFT_UNSIGNED,
)

private val SHIFT_OPS = setOf(
    Types.LEFT_SHIFT,
    Types.RIGHT_SHIFT,
    Types.RIGHT_SHIFT_UNSIGNED,
)

private val ARITHMETIC_OPS = setOf(
    Types.PLUS,
    Types.MINUS,
    Types.MULTIPLY,
    Types.DIVIDE,
    Types.MOD,
)

private val PRIMITIVE_INTEGRAL_TYPES = setOf(
    ClassHelper.byte_TYPE,
    ClassHelper.short_TYPE,
    ClassHelper.int_TYPE,
    ClassHelper.long_TYPE,
)

private val INTEGRAL_TARGET_TYPES = setOf(
    ClassHelper.byte_TYPE,
    ClassHelper.Byte_TYPE,
    ClassHelper.short_TYPE,
    ClassHelper.Short_TYPE,
    ClassHelper.int_TYPE,
    ClassHelper.Integer_TYPE,
    ClassHelper.long_TYPE,
    ClassHelper.Long_TYPE,
)

/** Compile-time evaluated value of a `static final` constant and its hover display string. */
data class EvaluatedConstant(val value: Any, val displayText: String)

/**
 * Pure, bounded-depth compile-time constant evaluator for `static final` fields and properties.
 */
object StaticConstantEvaluator {
    const val MAX_DEPTH = 16
    const val MAX_STRING_LENGTH = 120

    fun evaluateField(field: FieldNode): EvaluatedConstant? {
        if (!isStaticFinalNonEnum(field)) return null
        val owner = field.declaringClass ?: field.owner
        val visited = hashSetOf(field)
        val coerced = evalExpr(field.initialExpression, owner, field.type, visited, depth = 0)
            ?.let { ConstantFieldCoercion.coerce(it, field.type) }
        return coerced?.let { value ->
            formatConstant(value, field.type)?.let { EvaluatedConstant(value, it) }
        }
    }

    fun evaluateProperty(property: PropertyNode): EvaluatedConstant? {
        if (!property.isStatic || !Modifier.isFinal(property.modifiers)) return null
        val backing = property.field
        return if (backing != null && isStaticFinalNonEnum(backing)) {
            evaluateField(backing)
        } else {
            val raw = evalExpr(property.initialExpression, property.declaringClass, property.type, HashSet(), depth = 0)
            val coerced = raw?.let { ConstantFieldCoercion.coerce(it, property.type) }
            coerced?.let { value -> formatConstant(value, property.type)?.let { EvaluatedConstant(value, it) } }
        }
    }

    fun formatConstant(value: Any, targetType: ClassNode? = null): String? =
        ConstantDisplayFormatter.format(value, targetType)
}

private fun isStaticFinalNonEnum(field: FieldNode): Boolean =
    field.isStatic && field.isFinal && (field.modifiers and ACC_ENUM) == 0

private fun evalExpr(
    expression: Expression?,
    owner: ClassNode?,
    targetType: ClassNode?,
    visited: MutableSet<FieldNode>,
    depth: Int,
): Any? {
    if (expression == null || depth > StaticConstantEvaluator.MAX_DEPTH) return null
    return when (expression) {
        is ConstantExpression -> extractLiteral(expression)
        is UnaryMinusExpression -> evalUnaryMinus(expression, owner, visited, depth)
        is UnaryPlusExpression -> evalExpr(
            expression.expression,
            owner,
            targetType = null,
            visited,
            depth + 1,
        ) as? Number
        is BitwiseNegationExpression -> evalBitwiseNot(expression, owner, visited, depth)
        is CastExpression -> evalCast(expression, owner, targetType, visited, depth)
        is BinaryExpression -> evalBinary(expression, owner, targetType, visited, depth)
        is VariableExpression -> evalPeerConstant(expression.name, owner, visited, depth)
        is PropertyExpression -> evalPropertyConstant(expression, owner, visited, depth)
        else -> null
    }
}

private fun extractLiteral(expr: ConstantExpression): Any? = when (val value = expr.value) {
    is Byte, is Short, is Int, is Long, is Float, is Double, is BigInteger, is BigDecimal, is Boolean, is Char -> value
    is String -> value.takeIf { it.length <= StaticConstantEvaluator.MAX_STRING_LENGTH }
    else -> null
}

private fun evalUnaryMinus(
    expr: UnaryMinusExpression,
    owner: ClassNode?,
    visited: MutableSet<FieldNode>,
    depth: Int,
): Any? = when (val inner = evalExpr(expr.expression, owner, targetType = null, visited, depth + 1)) {
    is Byte -> -inner.toInt()
    is Short -> -inner.toInt()
    is Int -> if (inner == Int.MIN_VALUE) null else -inner
    is Long -> if (inner == Long.MIN_VALUE) null else -inner
    is Float -> if (inner.isFinite()) -inner else null
    is Double -> if (inner.isFinite()) -inner else null
    is BigInteger -> inner.negate()
    is BigDecimal -> inner.negate()
    else -> null
}

private fun evalBitwiseNot(
    expr: BitwiseNegationExpression,
    owner: ClassNode?,
    visited: MutableSet<FieldNode>,
    depth: Int,
): Any? = when (val inner = evalExpr(expr.expression, owner, targetType = null, visited, depth + 1)) {
    is Byte, is Short, is Int -> (inner as Number).toInt().inv()
    is Long -> inner.inv()
    else -> null
}

private fun evalCast(
    expr: CastExpression,
    owner: ClassNode?,
    targetType: ClassNode?,
    visited: MutableSet<FieldNode>,
    depth: Int,
): Any? {
    val innerTarget = if (ConstantFieldCoercion.sameBoxedType(expr.type, targetType)) targetType else null
    val inner = evalExpr(expr.expression, owner, innerTarget, visited, depth + 1) ?: return null
    val target = expr.type
    if (target == ClassHelper.STRING_TYPE) {
        return inner.toString().takeIf { it.length <= StaticConstantEvaluator.MAX_STRING_LENGTH }
    }
    val numeric: Number? = when (inner) {
        is Number -> inner
        is Char -> if (expr.isCoerce) null else inner.code
        is String -> if (!expr.isCoerce && inner.length == 1) inner[0].code else null
        else -> null
    }
    return numeric?.let { coerceToTarget(it, target) }
}

private fun coerceToTarget(num: Number, target: ClassNode): Any? = when (target) {
    ClassHelper.byte_TYPE, ClassHelper.Byte_TYPE -> num.toByte()
    ClassHelper.short_TYPE, ClassHelper.Short_TYPE -> num.toShort()
    ClassHelper.int_TYPE, ClassHelper.Integer_TYPE -> num.toInt()
    ClassHelper.long_TYPE, ClassHelper.Long_TYPE -> num.toLong()
    ClassHelper.float_TYPE, ClassHelper.Float_TYPE -> num.toFloat()
    ClassHelper.double_TYPE, ClassHelper.Double_TYPE -> num.toDouble()
    ClassHelper.char_TYPE, ClassHelper.Character_TYPE -> num.toInt().toChar()
    else -> null
}

private fun evalBinary(
    expr: BinaryExpression,
    owner: ClassNode?,
    targetType: ClassNode?,
    visited: MutableSet<FieldNode>,
    depth: Int,
): Any? {
    val left = evalExpr(expr.leftExpression, owner, targetType, visited, depth + 1) ?: return null
    val right = evalExpr(expr.rightExpression, owner, targetType, visited, depth + 1) ?: return null
    val op = expr.operation.type
    return when {
        op == Types.PLUS && (left is String || right is String) ->
            "$left$right".takeIf { it.length <= StaticConstantEvaluator.MAX_STRING_LENGTH }
        left !is Number || right !is Number -> null
        op in BITWISE_OPS -> ConstantBitwiseOps.evaluate(op, left, right)
        op in ARITHMETIC_OPS -> ConstantArithmeticOps.evaluate(op, left, right, targetType)
        else -> null
    }
}

private object ConstantBitwiseOps {
    fun evaluate(op: Int, left: Number, right: Number): Number? {
        if (!isJvmIntegral(left) || !isJvmIntegral(right)) return null
        val useLong = if (op in SHIFT_OPS) left is Long else (left is Long || right is Long)
        return if (useLong) {
            evalLongBitwise(op, left.toLong(), right.toLong(), right.toInt())
        } else {
            evalIntBitwise(op, left.toInt(), right.toInt())
        }
    }

    private fun evalLongBitwise(op: Int, l: Long, r: Long, shiftAmount: Int): Long? = when (op) {
        Types.BITWISE_AND -> l and r
        Types.BITWISE_OR -> l or r
        Types.BITWISE_XOR -> l xor r
        Types.LEFT_SHIFT -> l shl (shiftAmount and LONG_SHIFT_MASK)
        Types.RIGHT_SHIFT -> l shr (shiftAmount and LONG_SHIFT_MASK)
        Types.RIGHT_SHIFT_UNSIGNED -> l ushr (shiftAmount and LONG_SHIFT_MASK)
        else -> null
    }

    private fun evalIntBitwise(op: Int, l: Int, r: Int): Int? = when (op) {
        Types.BITWISE_AND -> l and r
        Types.BITWISE_OR -> l or r
        Types.BITWISE_XOR -> l xor r
        Types.LEFT_SHIFT -> l shl (r and INT_SHIFT_MASK)
        Types.RIGHT_SHIFT -> l shr (r and INT_SHIFT_MASK)
        Types.RIGHT_SHIFT_UNSIGNED -> l ushr (r and INT_SHIFT_MASK)
        else -> null
    }
}

private object ConstantArithmeticOps {
    fun evaluate(op: Int, left: Number, right: Number, targetType: ClassNode?): Number? = when {
        left is Double || right is Double || left is Float || right is Float ->
            evalDouble(op, left.toDouble(), right.toDouble(), targetType)
        left is BigDecimal || right is BigDecimal -> evalBigDecimal(op, left, right, targetType)
        left is BigInteger || right is BigInteger -> evalBigInteger(op, left, right, targetType)
        isJvmIntegral(left) && isJvmIntegral(right) -> evalJvmIntegral(op, left, right, targetType)
        else -> evalDouble(op, left.toDouble(), right.toDouble(), targetType)
    }

    private fun evalJvmIntegral(op: Int, left: Number, right: Number, targetType: ClassNode?): Number? {
        val isLong = left is Long || right is Long
        if (op == Types.DIVIDE) {
            return evalIntegralDivision(left.toLong(), right.toLong(), isLong, targetType)
        }
        return if (isLong) {
            evalLong(op, left.toLong(), right.toLong())
        } else {
            evalInt(op, left.toInt(), right.toInt())
        }
    }

    private fun evalIntegralDivision(l: Long, r: Long, isLong: Boolean, targetType: ClassNode?): Number? {
        val overflows = r == 0L || (isLong && l == Long.MIN_VALUE && r == -1L) ||
            (!isLong && l == Int.MIN_VALUE.toLong() && r == -1L)
        if (overflows) return null
        val isExact = l % r == 0L
        val expectsPrimitiveIntegral = targetType in PRIMITIVE_INTEGRAL_TYPES
        return when {
            isExact || expectsPrimitiveIntegral -> if (isLong) l / r else (l.toInt() / r.toInt())
            else -> tryBigDecimalDivide(BigDecimal.valueOf(l), BigDecimal.valueOf(r), targetType = null)
        }
    }

    private fun evalBigDecimal(op: Int, left: Number, right: Number, targetType: ClassNode?): Number? {
        val l = ConstantFieldCoercion.coerceBigDecimal(left) ?: return null
        val r = ConstantFieldCoercion.coerceBigDecimal(right) ?: return null
        if (!isSafeBigDecimalOperands(op, l, r)) return null
        return when (op) {
            Types.PLUS -> l.add(r)
            Types.MINUS -> l.subtract(r)
            Types.MULTIPLY -> l.multiply(r)
            Types.DIVIDE -> tryBigDecimalDivide(l, r, targetType)
            Types.MOD -> if (r.compareTo(BigDecimal.ZERO) == 0) null else l.remainder(r)
            else -> null
        }?.takeIf { it !is BigDecimal || it.precision() <= MAX_BIGDECIMAL_PRECISION }
    }

    private fun isSafeBigDecimalOperands(op: Int, l: BigDecimal, r: BigDecimal): Boolean {
        val withinPrecision = l.precision() <= MAX_BIGDECIMAL_PRECISION && r.precision() <= MAX_BIGDECIMAL_PRECISION
        val withinScale = abs(l.scale().toLong()) <= MAX_BIGDECIMAL_OP_SCALE &&
            abs(r.scale().toLong()) <= MAX_BIGDECIMAL_OP_SCALE
        val scaleDiffSafe = (op != Types.PLUS && op != Types.MINUS) ||
            abs(l.scale().toLong() - r.scale().toLong()) <= MAX_BIGDECIMAL_SCALE_DIFF
        return withinPrecision && withinScale && scaleDiffSafe
    }

    private fun evalBigInteger(op: Int, left: Number, right: Number, targetType: ClassNode?): Number? {
        val l = ConstantFieldCoercion.coerceBigInteger(left) ?: return null
        val r = ConstantFieldCoercion.coerceBigInteger(right) ?: return null
        return when (op) {
            Types.PLUS -> l.add(r)
            Types.MINUS -> l.subtract(r)
            Types.MULTIPLY -> l.multiply(r)
            Types.DIVIDE -> evalBigIntegerDivision(l, r, targetType)
            Types.MOD -> if (r == BigInteger.ZERO) null else l.remainder(r)
            else -> null
        }
    }

    private fun evalBigIntegerDivision(l: BigInteger, r: BigInteger, targetType: ClassNode?): Number? {
        if (r == BigInteger.ZERO) return null
        val exact = l.remainder(r) == BigInteger.ZERO
        return if (exact || targetType in PRIMITIVE_INTEGRAL_TYPES) {
            l.divide(r)
        } else {
            tryBigDecimalDivide(BigDecimal(l), BigDecimal(r), targetType = null)
        }
    }

    private fun tryBigDecimalDivide(l: BigDecimal, r: BigDecimal, targetType: ClassNode?): Number? {
        if (r.compareTo(BigDecimal.ZERO) == 0) return null
        if (targetType in PRIMITIVE_INTEGRAL_TYPES) {
            return tryTruncatedBigDecimalDivide(l, r, targetType)
        }
        return try {
            l.divide(r)
        } catch (_: ArithmeticException) {
            null
        }
    }

    private fun tryTruncatedBigDecimalDivide(l: BigDecimal, r: BigDecimal, targetType: ClassNode?): Number? {
        val isLongTarget = targetType == ClassHelper.long_TYPE
        val leftMagnitude = l.precision().toLong() - l.scale().toLong()
        val rightMagnitude = r.precision().toLong() - r.scale().toLong()
        val exact = when {
            l.compareTo(BigDecimal.ZERO) == 0 -> 0L
            leftMagnitude - rightMagnitude > MAX_INTEGRAL_QUOTIENT_DIGITS -> null
            else -> try {
                l.divideToIntegralValue(r).longValueExact()
            } catch (_: ArithmeticException) {
                null
            }
        }
        return when {
            exact == null -> null
            isLongTarget -> exact
            exact in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() -> exact.toInt()
            else -> null
        }
    }

    private fun evalDouble(op: Int, l: Double, r: Double, targetType: ClassNode?): Number? {
        val result = when (op) {
            Types.PLUS -> l + r
            Types.MINUS -> l - r
            Types.MULTIPLY -> l * r
            Types.DIVIDE -> if (r == 0.0) null else l / r
            Types.MOD -> if (r == 0.0) null else l % r
            else -> null
        }?.takeIf { it.isFinite() } ?: return null
        return if (op == Types.DIVIDE && targetType != null && targetType in PRIMITIVE_INTEGRAL_TYPES) {
            truncateDoubleQuotient(result, targetType)
        } else {
            result
        }
    }

    private fun evalInt(op: Int, l: Int, r: Int): Int? = try {
        when (op) {
            Types.PLUS -> Math.addExact(l, r)
            Types.MINUS -> Math.subtractExact(l, r)
            Types.MULTIPLY -> Math.multiplyExact(l, r)
            Types.MOD -> if (r == 0) null else l % r
            else -> null
        }
    } catch (_: ArithmeticException) {
        null
    }

    private fun evalLong(op: Int, l: Long, r: Long): Long? = try {
        when (op) {
            Types.PLUS -> Math.addExact(l, r)
            Types.MINUS -> Math.subtractExact(l, r)
            Types.MULTIPLY -> Math.multiplyExact(l, r)
            Types.MOD -> if (r == 0L) null else l % r
            else -> null
        }
    } catch (_: ArithmeticException) {
        null
    }
}

private fun evalPeerConstant(name: String, owner: ClassNode?, visited: MutableSet<FieldNode>, depth: Int): Any? {
    val field = owner?.redirect()?.getDeclaredField(name) ?: return null
    if (!isStaticFinalNonEnum(field) || !visited.add(field)) return null
    return try {
        val raw = evalExpr(field.initialExpression, owner, field.type, visited, depth + 1) ?: return null
        ConstantFieldCoercion.coerce(raw, field.type)
    } finally {
        visited.remove(field)
    }
}

private fun evalPropertyConstant(
    expr: PropertyExpression,
    owner: ClassNode?,
    visited: MutableSet<FieldNode>,
    depth: Int,
): Any? {
    val name = expr.propertyAsString ?: return null
    val receiver = expr.objectExpression
    val targetOwner = when {
        receiver is ClassExpression -> receiver.type.redirect()
        receiver is VariableExpression && receiver.isThisExpression -> owner
        else -> return null
    }
    return evalPeerConstant(name, targetOwner, visited, depth)
}

private object ConstantFieldCoercion {
    fun sameBoxedType(a: ClassNode, b: ClassNode?): Boolean =
        b != null && ClassHelper.getWrapper(a).redirect().name == ClassHelper.getWrapper(b).redirect().name

    fun coerce(raw: Any, fieldType: ClassNode): Any? {
        val target = fieldType.redirect()
        return when (target) {
            ClassHelper.OBJECT_TYPE -> raw
            ClassHelper.char_TYPE, ClassHelper.Character_TYPE -> coerceChar(raw)
            ClassHelper.boolean_TYPE, ClassHelper.Boolean_TYPE -> raw as? Boolean
            ClassHelper.STRING_TYPE -> raw as? String
            else -> coerceNumeric(raw, target)
                ?: if (target.name == "java.lang.CharSequence") raw as? String else null
        }
    }

    private fun coerceNumeric(raw: Any, target: ClassNode): Number? = when (target) {
        ClassHelper.byte_TYPE, ClassHelper.Byte_TYPE -> coerceIntegral(
            raw,
            Byte.MIN_VALUE.toLong(),
            Byte.MAX_VALUE.toLong(),
        )?.toByte()
        ClassHelper.short_TYPE, ClassHelper.Short_TYPE -> coerceIntegral(
            raw,
            Short.MIN_VALUE.toLong(),
            Short.MAX_VALUE.toLong(),
        )?.toShort()
        ClassHelper.int_TYPE, ClassHelper.Integer_TYPE -> coerceIntegral(
            raw,
            Int.MIN_VALUE.toLong(),
            Int.MAX_VALUE.toLong(),
        )?.toInt()
        ClassHelper.long_TYPE, ClassHelper.Long_TYPE -> coerceIntegral(raw, Long.MIN_VALUE, Long.MAX_VALUE)
        ClassHelper.float_TYPE, ClassHelper.Float_TYPE -> (raw as? Number)?.toFloat()?.takeIf { it.isFinite() }
        ClassHelper.double_TYPE, ClassHelper.Double_TYPE -> (raw as? Number)?.toDouble()?.takeIf { it.isFinite() }
        ClassHelper.BigDecimal_TYPE -> coerceBigDecimal(raw)
        ClassHelper.BigInteger_TYPE -> coerceBigInteger(raw)
        ClassHelper.Number_TYPE -> raw as? Number
        else -> null
    }

    private fun coerceIntegral(raw: Any, min: Long, max: Long): Long? {
        val value: Long? = when (raw) {
            is Byte, is Short, is Int, is Long -> (raw as Number).toLong()
            is BigInteger -> if (raw.bitLength() < Long.SIZE_BITS) raw.longValueExact() else null
            is BigDecimal -> tryBigDecimalToExactLong(raw)
            else -> null
        }
        return value?.takeIf { it in min..max }
    }

    private fun tryBigDecimalToExactLong(raw: BigDecimal): Long? {
        val inBounds = raw.precision() <= MAX_BIGDECIMAL_PRECISION &&
            abs(raw.scale().toLong()) <= MAX_PLAIN_DECIMAL_LENGTH
        return if (inBounds) {
            try {
                raw.longValueExact()
            } catch (_: ArithmeticException) {
                null
            }
        } else {
            null
        }
    }

    fun coerceBigDecimal(raw: Any): BigDecimal? = when (raw) {
        is BigDecimal -> raw
        is BigInteger -> if (raw.bitLength() <= MAX_BIGINTEGER_BITS) BigDecimal(raw) else null
        is Byte, is Short, is Int, is Long -> BigDecimal.valueOf((raw as Number).toLong())
        is Float -> if (raw.isFinite()) BigDecimal(raw.toString()) else null
        is Double -> if (raw.isFinite()) BigDecimal.valueOf(raw) else null
        else -> null
    }

    fun coerceBigInteger(raw: Any): BigInteger? = when (raw) {
        is BigInteger -> raw.takeIf { it.bitLength() <= MAX_BIGINTEGER_BITS }
        is Byte, is Short, is Int, is Long -> BigInteger.valueOf((raw as Number).toLong())
        else -> null
    }

    private fun coerceChar(raw: Any): Char? = when (raw) {
        is Char -> raw
        is String -> if (raw.length == 1) raw[0] else null
        else -> coerceIntegral(raw, 0L, Char.MAX_VALUE.code.toLong())?.toInt()?.toChar()
    }
}

private object ConstantDisplayFormatter {
    fun format(value: Any, targetType: ClassNode?): String? = when (value) {
        is Byte, is Short, is Int, is Long -> formatIntegral(value as Number, targetType)
        is BigInteger -> formatBigInteger(value)
        is Float -> if (value.isFinite()) value.toString() else null
        is Double -> if (value.isFinite()) value.toString() else null
        is BigDecimal -> formatBigDecimal(value, targetType)
        is Boolean -> value.toString()
        is Char -> formatStringWithControlEscapes(value.toString())
        is String -> if (value.length <= StaticConstantEvaluator.MAX_STRING_LENGTH) {
            formatStringWithControlEscapes(value)
        } else {
            null
        }
        else -> null
    }

    private fun formatIntegral(number: Number, targetType: ClassNode?): String {
        val isLong = number is Long || targetType == ClassHelper.long_TYPE || targetType == ClassHelper.Long_TYPE
        val n = number.toLong()
        if (n < 0L || n <= SMALL_DECIMAL_MAX) return n.toString()
        val hex = if (isLong) java.lang.Long.toHexString(n) else Integer.toHexString(n.toInt())
        return "$n (0x$hex)"
    }

    private fun formatBigInteger(value: BigInteger): String? = when {
        value.bitLength() > MAX_BIGINTEGER_BITS -> null
        value.signum() < 0 || value <= BigInteger.valueOf(SMALL_DECIMAL_MAX) -> value.toString()
        else -> "$value (0x${value.toString(RADIX_HEX)})"
    }

    private fun formatBigDecimal(value: BigDecimal, targetType: ClassNode?): String? {
        if (value.precision() > MAX_BIGDECIMAL_PRECISION) return null
        if (targetType != null && targetType in INTEGRAL_TARGET_TYPES) {
            return ConstantFieldCoercion.coerce(value, targetType)?.let {
                formatIntegral(it as Number, targetType)
            }
        }
        return if (projectedPlainLength(value) <= MAX_PLAIN_DECIMAL_LENGTH) {
            val stripped = value.stripTrailingZeros()
            if (stripped.scale() > 0) stripped.toPlainString() else value.toPlainString()
        } else {
            value.toString().takeIf { it.length <= MAX_SCIENTIFIC_DECIMAL_LENGTH }
        }
    }

    private fun projectedPlainLength(value: BigDecimal): Long {
        val scale = value.scale().toLong()
        val precision = value.precision().toLong()
        val intDigits = precision - scale
        return when {
            scale <= 0L -> intDigits
            intDigits > 0L -> precision + 1L
            else -> 2L + scale
        }
    }

    private fun formatStringWithControlEscapes(raw: String): String {
        val inspected = FormatHelper.inspect(raw)
        return buildString(inspected.length) {
            for (ch in inspected) {
                if (Character.isISOControl(ch)) {
                    append("\\u")
                    append(ch.code.toString(RADIX_HEX).padStart(HEX_ESCAPE_WIDTH, '0'))
                } else {
                    append(ch)
                }
            }
        }
    }
}

private fun truncateDoubleQuotient(value: Double, targetType: ClassNode): Number? {
    val truncated = truncate(value)
    return when {
        targetType == ClassHelper.long_TYPE ->
            truncated.takeIf { it >= Long.MIN_VALUE.toDouble() && it < Long.MAX_VALUE.toDouble() }?.toLong()
        truncated >= Int.MIN_VALUE.toDouble() && truncated <= Int.MAX_VALUE.toDouble() -> truncated.toInt()
        else -> null
    }
}

private fun isJvmIntegral(number: Number): Boolean =
    number is Byte || number is Short || number is Int || number is Long
