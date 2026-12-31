// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.SpreadExpression
import org.codehaus.groovy.ast.expr.TupleExpression

/** Supertypes of `java.util.LinkedHashMap` (the runtime class of Groovy map and named-argument expressions). */
private val MAP_COMPATIBLE_TYPES = setOf(
    "java.lang.Object",
    "Object",
    "java.util.Map",
    "Map",
    "java.util.SequencedMap",
    "SequencedMap",
    "java.util.AbstractMap",
    "AbstractMap",
    "java.util.HashMap",
    "HashMap",
    "java.util.LinkedHashMap",
    "LinkedHashMap",
    "java.io.Serializable",
    "Serializable",
    "java.lang.Cloneable",
    "Cloneable",
)

/** Supertypes of `groovy.lang.Closure` (interfaces are handled separately for Groovy SAM coercion). */
private val CLOSURE_COMPATIBLE_TYPES = setOf(
    "java.lang.Object",
    "Object",
    "groovy.lang.Closure",
    "Closure",
    "groovy.lang.GroovyObjectSupport",
    "GroovyObjectSupport",
    "groovy.lang.GroovyObject",
    "GroovyObject",
    "groovy.lang.GroovyCallable",
    "GroovyCallable",
    "java.lang.Runnable",
    "Runnable",
    "java.util.concurrent.Callable",
    "Callable",
    "java.io.Serializable",
    "Serializable",
    "java.lang.Cloneable",
    "Cloneable",
)

/** Unresolved simple names (at early parse phases) that cannot accept a Groovy Map or Closure argument. */
private val KNOWN_UNRESOLVED_SCALAR_TYPES = setOf(
    "String",
    "File",
    "Integer",
    "Long",
    "Short",
    "Byte",
    "Double",
    "Float",
    "Boolean",
    "Character",
    "Number",
    "BigDecimal",
    "BigInteger",
    "List",
    "Set",
    "Collection",
    "Pattern",
    "Class",
    "Binding",
    "MetaClass",
)

/**
 * Whether [this] class declares or inherits a member named [name] that shadows [targetNode].
 *
 * Fields and properties declared on [this] class shadow any reference. When [targetNode] is a
 * [MethodCallExpression], user-declared methods on [this] class shadow by name, whereas inherited
 * methods (such as `Object.notify()`, `Script.evaluate(String)`, or `Script.print(Object)`) and
 * compiler-generated script methods only shadow when [targetNode]'s arguments fit an overload.
 */
fun ClassNode.declaresScriptMember(name: String, targetNode: ASTNode? = null): Boolean {
    if (getDeclaredField(name) != null || getProperty(name) != null) return true
    val call = targetNode as? MethodCallExpression ?: return false
    return hasUserDeclaredMethod(name) || hasMatchingInheritedOrGeneratedMethod(name, call)
}

private fun ClassNode.hasUserDeclaredMethod(name: String): Boolean =
    getDeclaredMethods(name).any { it.isUserDeclaredOn(this) }

private fun MethodNode.isUserDeclaredOn(owner: ClassNode): Boolean =
    declaringClass === owner && !isScriptBody && !isSynthetic && !isGeneratedScriptMain(owner)

/**
 * Groovy's `ModuleNode.createStatementsClass()` synthesizes `public static void main(String[] args)`
 * on every script class without setting `ACC_SYNTHETIC` or a source position (`lineNumber == -1`).
 */
private fun MethodNode.isGeneratedScriptMain(owner: ClassNode): Boolean {
    if (!owner.isScript || lineNumber >= 0 || name != "main") return false
    if (!isPublic || !isStatic || !ClassHelper.isPrimitiveVoid(returnType)) return false
    val paramType = parameters?.singleOrNull()?.type
    return paramType != null && paramType.isArray && paramType.componentType == ClassHelper.STRING_TYPE
}

private fun ClassNode.hasMatchingInheritedOrGeneratedMethod(name: String, call: MethodCallExpression): Boolean =
    methodsSafe(name).any { method ->
        !method.isUserDeclaredOn(this) &&
            method.isAccessibleFromSubclass(this) &&
            method.matchesCallArguments(call)
    }

private fun MethodNode.isAccessibleFromSubclass(subclass: ClassNode): Boolean =
    !isStaticConstructor && (declaringClass === subclass || !isPrivate)

private fun MethodNode.matchesCallArguments(call: MethodCallExpression): Boolean {
    val arguments = call.argumentExpressions()
    return parameterVariants(parameters?.toList().orEmpty()).any { variant ->
        variant.matchesArguments(arguments)
    }
}

private fun MethodCallExpression.argumentExpressions(): List<Expression> = when (val args = arguments) {
    is TupleExpression -> args.expressions
    null -> emptyList()
    else -> listOf(args)
}

private fun parameterVariants(parameters: List<Parameter>): List<List<Parameter>> {
    val variants = mutableListOf(parameters)
    var remaining = parameters
    while (true) {
        val optionalIndex = remaining.indexOfLast { it.hasInitialExpression() }
        if (optionalIndex < 0) return variants
        remaining = remaining.filterIndexed { index, _ -> index != optionalIndex }
        variants.add(remaining)
    }
}

private fun List<Parameter>.matchesArguments(arguments: List<Expression>): Boolean {
    // Groovy allows varargs calls against any trailing array parameter (e.g. Script.printf(String, Object[])).
    val isVarArgs = isNotEmpty() && last().type.isArray
    val spreadIndex = arguments.indexOfFirst { it is SpreadExpression }
    if (spreadIndex >= 0) {
        return matchesSpreadArguments(arguments, spreadIndex, isVarArgs)
    }
    val arityFits = if (isVarArgs) arguments.size >= size - 1 else arguments.size == size
    if (!arityFits) return false
    return arguments.indices.all { index ->
        argumentFitsAt(arguments[index], index, arguments.size, isVarArgs)
    }
}

private fun List<Parameter>.matchesSpreadArguments(
    arguments: List<Expression>,
    firstSpreadIndex: Int,
    isVarArgs: Boolean,
): Boolean {
    val nonSpreadCount = arguments.count { it !is SpreadExpression }
    if (!isVarArgs && nonSpreadCount > size) return false
    val lastSpreadIndex = arguments.indexOfLast { it is SpreadExpression }
    var nonSpreadBefore = 0
    for (index in arguments.indices) {
        val argument = arguments[index]
        if (argument is SpreadExpression) continue
        val nonSpreadAfter = nonSpreadCount - nonSpreadBefore - 1
        val fits = when {
            index < firstSpreadIndex -> argumentFitsAt(
                argument = argument,
                index = index,
                totalArguments = arguments.size,
                isVarArgs = isVarArgs,
                allowDirectArray = true,
            )
            isVarArgs -> argumentFitsVarargsAfterSpread(argument, nonSpreadBefore)
            index > lastSpreadIndex -> argument.fitsParameter(this[size - 1 - nonSpreadAfter])
            else -> (nonSpreadBefore..(size - 1 - nonSpreadAfter)).any { paramIndex ->
                argument.fitsParameter(this[paramIndex])
            }
        }
        if (!fits) return false
        nonSpreadBefore++
    }
    return true
}

private fun List<Parameter>.argumentFitsVarargsAfterSpread(argument: Expression, minParamIndex: Int): Boolean {
    val fixedCount = size - 1
    val fitsFixed = (minParamIndex until fixedCount).any { paramIndex ->
        argument.fitsParameter(this[paramIndex])
    }
    return fitsFixed || argument.fitsVarargsParameter(last(), allowDirectArray = true)
}

private fun List<Parameter>.argumentFitsAt(
    argument: Expression,
    index: Int,
    totalArguments: Int,
    isVarArgs: Boolean,
    allowDirectArray: Boolean = totalArguments == size,
): Boolean = if (isVarArgs && index >= size - 1) {
    argument.fitsVarargsParameter(last(), allowDirectArray)
} else {
    argument.fitsParameter(this[index])
}

private fun Expression.fitsParameter(parameter: Parameter): Boolean =
    fitsType(parameter.type, isDynamicParam = parameter.isDynamicTyped)

private fun Expression.fitsVarargsParameter(parameter: Parameter, allowDirectArray: Boolean): Boolean {
    val component = parameter.type.componentType
    if (component != null && fitsType(component, isDynamicParam = false)) return true
    return allowDirectArray && fitsType(parameter.type, isDynamicParam = parameter.isDynamicTyped)
}

private fun Expression.fitsType(type: ClassNode, isDynamicParam: Boolean): Boolean = when (this) {
    is MapExpression -> type.acceptsMap(isDynamicParam)
    is ClosureExpression -> type.acceptsClosure(isDynamicParam)
    else -> true
}

private fun ClassNode.acceptsMap(isDynamicParam: Boolean): Boolean = when {
    isDynamicParam || isGenericsPlaceHolder -> true
    name in MAP_COMPATIBLE_TYPES -> true
    isArray || ClassHelper.isPrimitiveType(this) -> false
    isResolved -> false
    else -> name !in KNOWN_UNRESOLVED_SCALAR_TYPES && name != "Closure"
}

private fun ClassNode.acceptsClosure(isDynamicParam: Boolean): Boolean = when {
    isDynamicParam || isGenericsPlaceHolder -> true
    name in CLOSURE_COMPATIBLE_TYPES -> true
    isArray || ClassHelper.isPrimitiveType(this) -> false
    isInterface -> true
    isResolved -> false
    else -> name !in KNOWN_UNRESOLVED_SCALAR_TYPES && name != "Map"
}
