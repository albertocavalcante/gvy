// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.api.internal.ast.implementsInterfaceSafe
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.SemanticTypeFormatter
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.GenericsType
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.SpreadExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression

private const val MAX_DESTRUCTURE_TYPE_DEPTH = 16
private val TUPLE_FQN_REGEX = Regex("""^groovy\.lang\.Tuple(?:[1-9]|1[0-6])$""")
private val ITERABLE_TYPE: ClassNode = ClassHelper.makeWithoutCaching("java.lang.Iterable")
private val KNOWN_ITERABLE_FQNS = setOf(
    "java.lang.Iterable",
    "java.util.Collection",
    "java.util.List",
    "java.util.ArrayList",
    "java.util.LinkedList",
    "java.util.Set",
    "java.util.HashSet",
    "java.util.LinkedHashSet",
    "java.util.TreeSet",
    "java.util.Queue",
    "java.util.Deque",
)

/** Hover-ready destructuring metadata for one variable inside `def (a, b) = rhs`. */
data class DestructuredVariableInfo(
    val variable: VariableExpression,
    val index: Int,
    val elementType: SemanticType,
    val rhsType: SemanticType,
    val rhsDisplayType: String?,
    val isExplicitlyTyped: Boolean,
)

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
 * from:
 * - positional elements of a [ListExpression] (stopping at the first [SpreadExpression]),
 * - `groovy.lang.Tuple1`..`Tuple16` generic type arguments (or constructor arguments),
 * - `java.util.Map$Entry<K, V>` (`0 -> K`, `1 -> V`),
 * - `java.util.List<T>` / `Iterable<T>` element type `T`,
 * - array component type;
 * otherwise they resolve to [SemanticType.Dynamic].
 */
internal fun DeclarationExpression.destructuredVariableTypes(
    context: NativeTypeContext,
): List<Pair<VariableExpression, SemanticType>> {
    val topLevelTuple = leftExpression as? TupleExpression
    val tupleElements = topLevelTuple?.expressions.orEmpty()
    val isFlatTuple = topLevelTuple != null && tupleElements.none { it is TupleExpression }

    if (isFlatTuple) {
        val listPrefix = (rightExpression as? ListExpression)
            ?.expressions
            .orEmpty()
            .takeWhile { it !is SpreadExpression }
        val rhsSemantic = if (rightExpression !is ListExpression) context.calculateType(rightExpression) else null
        return tupleElements.mapIndexedNotNull { index, expr ->
            val variable = expr as? VariableExpression ?: return@mapIndexedNotNull null
            val type = when {
                !variable.isDynamicTyped -> NativeTypeContext.fromClassNode(variable.originType)
                rightExpression is ListExpression ->
                    listPrefix.getOrNull(index)?.let { context.calculateType(it) }
                        ?: SemanticType.Dynamic("destructured variable: ${variable.name}")
                else -> inferRhsElementType(rightExpression, rhsSemantic, index, context)
                    ?: SemanticType.Dynamic("destructured variable: ${variable.name}")
            }
            variable to type
        }
    }

    return declaredVariables().map { variable ->
        val type = if (!variable.isDynamicTyped) {
            NativeTypeContext.fromClassNode(variable.originType)
        } else {
            SemanticType.Dynamic("destructured variable: ${variable.name}")
        }
        variable to type
    }
}

/** Resolves all `(variable, type)` pairs for a multi-assignment [declaration] in [module]. */
fun GroovySemantics.resolveDestructuredDeclaration(
    declaration: DeclarationExpression,
    module: ModuleNode,
): List<Pair<VariableExpression, SemanticType>> {
    val context = getContext(module) ?: return declaration.declaredVariables().map {
        it to NativeTypeContext.fromClassNode(it.originType)
    }
    return declaration.destructuredVariableTypes(context)
}

/**
 * Resolves destructuring hover info for [variable] (either its declaration or a reference to it)
 * declared inside a multi-assignment [declaration].
 */
fun GroovySemantics.resolveDestructuredVariable(
    variable: VariableExpression,
    declaration: DeclarationExpression,
    module: ModuleNode,
): DestructuredVariableInfo? {
    val context = getContext(module) ?: return null
    val pairs = declaration.destructuredVariableTypes(context)
    val targetBinding = variable.accessedVariable
    val identityIndex = pairs.indexOfFirst { (declared, _) ->
        declared === variable || declared === targetBinding
    }
    val entryIndex = if (identityIndex >= 0) {
        identityIndex
    } else {
        pairs.indexOfFirst { (declared, _) -> declared.name == variable.name }
    }
    if (entryIndex < 0) return null
    val (declared, elementType) = pairs[entryIndex]
    val rhsType = context.calculateType(declaration.rightExpression)
    val rhsClassNode = extractRhsClassNodeWithGenerics(declaration.rightExpression)
    val rhsDisplay = rhsClassNode?.takeUnless { ClassHelper.isDynamicTyped(it) }?.displayNameWithArguments()
        ?: rhsType.takeUnless { it is SemanticType.Dynamic || it is SemanticType.Unknown || it is SemanticType.Null }
            ?.let(SemanticTypeFormatter::formatForHover)
    return DestructuredVariableInfo(
        variable = declared,
        index = entryIndex,
        elementType = elementType,
        rhsType = rhsType,
        rhsDisplayType = rhsDisplay,
        isExplicitlyTyped = !declared.isDynamicTyped,
    )
}

/**
 * Finds the enclosing multi-assignment [DeclarationExpression] that declares [variable]
 * (whether [variable] is the declaration itself or a later reference to it).
 */
fun findDestructuringDeclaration(variable: VariableExpression, module: ModuleNode?): DeclarationExpression? {
    module ?: return null
    val targetVar = variable.accessedVariable
    var found: DeclarationExpression? = null
    val visitor = object : CodeVisitorSupport() {
        override fun visitDeclarationExpression(expression: DeclarationExpression) {
            if (found == null && expression.isMultipleAssignmentDeclaration) {
                val match = expression.declaredVariables().any { declared ->
                    declared === variable || declared === targetVar
                }
                if (match) {
                    found = expression
                    return
                }
            }
            super.visitDeclarationExpression(expression)
        }
    }
    module.statementBlock?.visit(visitor)
    if (found == null) {
        module.classes.forEach { cls ->
            cls.fields.forEach { it.initialExpression?.visit(visitor) }
            cls.objectInitializerStatements.orEmpty().forEach { it.visit(visitor) }
            cls.methods.forEach { it.code?.visit(visitor) }
            cls.declaredConstructors.forEach { it.code?.visit(visitor) }
        }
    }
    return found
}

private fun inferRhsElementType(
    rightExpression: Expression,
    rhsSemantic: SemanticType?,
    index: Int,
    context: NativeTypeContext,
): SemanticType? {
    // 1. Check AST ClassNode first because ClassNode retains declared generic type arguments
    //    (e.g., `Tuple2<String, Integer> pair`, `List<Double> xs`, `Map.Entry<String, Long> e`).
    extractRhsClassNodeWithGenerics(rightExpression)?.let { classNode ->
        inferFromClassNode(classNode, index)?.let { return it }
    }

    // 2. For `new Tuple2('a', 1)` without explicit type args, infer from positional constructor args.
    if (rightExpression is ConstructorCallExpression && TUPLE_FQN_REGEX.matches(rightExpression.type.name)) {
        val args = extractConstructorCallArguments(rightExpression)
        args.getOrNull(index)?.let { arg ->
            return context.calculateType(arg)
        }
    }

    // 3. Fall back to SemanticType (e.g., inferred `ArrayList<Integer>` or `SemanticType.Array`).
    return rhsSemantic?.let { inferFromSemanticType(it, index) }
}

private fun extractRhsClassNodeWithGenerics(expr: Expression): ClassNode? {
    val variable = expr as? VariableExpression
    val origin = variable?.accessedVariable?.originType ?: variable?.originType
    if (origin != null && !ClassHelper.isDynamicTyped(origin)) {
        return origin
    }
    val exprType = expr.type
    return exprType?.takeUnless { ClassHelper.isDynamicTyped(it) }
}

private fun inferFromClassNode(node: ClassNode, index: Int): SemanticType? {
    val fqn = node.redirect().name
    val typeArgs = node.genericsTypes.orEmpty()
    val isIterable = fqn in KNOWN_ITERABLE_FQNS || node.redirect().implementsInterfaceSafe(ITERABLE_TYPE)
    return when {
        node.isArray -> classNodeToSemanticTypeWithGenerics(node.componentType, depth = 0)
        TUPLE_FQN_REGEX.matches(fqn) ->
            typeArgs.getOrNull(index)?.let { genericsTypeToSemanticType(it, depth = 0) }
        fqn == "java.util.Map\$Entry" || fqn == "java.util.Map.Entry" ->
            if (index in 0..1) typeArgs.getOrNull(index)?.let { genericsTypeToSemanticType(it, depth = 0) } else null
        isIterable -> inferIterableElementType(node, fqn, typeArgs)
        else -> null
    }
}

private fun inferIterableElementType(node: ClassNode, fqn: String, typeArgs: Array<out GenericsType>): SemanticType? {
    val fromHierarchy = resolveAncestorGenericsType(node, "java.lang.Iterable")
    if (fromHierarchy != null) {
        return genericsTypeToSemanticType(fromHierarchy, depth = 0)
    }
    return if (fqn in KNOWN_ITERABLE_FQNS && typeArgs.size == 1) {
        genericsTypeToSemanticType(typeArgs.single(), depth = 0)
    } else {
        null
    }
}

private fun inferFromSemanticType(type: SemanticType, index: Int): SemanticType? = when (type) {
    is SemanticType.Array -> type.componentType
    is SemanticType.Known -> when {
        TUPLE_FQN_REGEX.matches(type.fqn) -> type.typeArgs.getOrNull(index)
        type.fqn == "java.util.Map\$Entry" || type.fqn == "java.util.Map.Entry" ->
            if (index in 0..1) type.typeArgs.getOrNull(index) else null
        type.fqn in KNOWN_ITERABLE_FQNS && type.typeArgs.size == 1 -> type.typeArgs.single()
        else -> null
    }
    else -> null
}

private fun genericsTypeToSemanticType(gt: GenericsType, depth: Int): SemanticType? = when {
    depth >= MAX_DESTRUCTURE_TYPE_DEPTH || gt.isPlaceholder -> null
    gt.isWildcard ->
        if (depth == 0 && gt.lowerBound == null) {
            val upper = gt.upperBounds
                ?.filter { !it.isGenericsPlaceHolder && it.name != "java.lang.Object" }
                .orEmpty()
            upper.singleOrNull()?.let { classNodeToSemanticTypeWithGenerics(it, depth + 1) }
        } else {
            null
        }
    else ->
        gt.type
            ?.takeUnless { it.isGenericsPlaceHolder }
            ?.let { classNodeToSemanticTypeWithGenerics(it, depth + 1) }
}

private fun classNodeToSemanticTypeWithGenerics(node: ClassNode, depth: Int): SemanticType {
    if (depth >= MAX_DESTRUCTURE_TYPE_DEPTH) return NativeTypeContext.fromClassNode(node)
    if (node.isArray) return SemanticType.Array(classNodeToSemanticTypeWithGenerics(node.componentType, depth + 1))
    val base = NativeTypeContext.fromClassNode(node)
    val generics = node.genericsTypes
    val rawOnly = base !is SemanticType.Known || generics.isNullOrEmpty() || node === node.redirect()
    return if (rawOnly) {
        base
    } else {
        val converted = generics.map { gt -> genericsTypeToSemanticType(gt, depth + 1) }
        if (converted.any { it == null }) base else SemanticType.Known(base.fqn, converted.filterNotNull())
    }
}

private fun Expression?.collectDeclaredVariables(): List<VariableExpression> = when (this) {
    is VariableExpression -> listOf(this)
    is TupleExpression -> expressions.orEmpty().flatMap { it.collectDeclaredVariables() }
    else -> emptyList()
}
