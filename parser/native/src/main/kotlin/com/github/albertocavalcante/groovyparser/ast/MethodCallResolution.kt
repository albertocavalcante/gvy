// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.SpreadExpression
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Selects the best matching method declaration for [call] among [candidates] in the same file.
 * `super.m()` calls are routed to [resolveSuperMethod] before calling this helper.
 * Excludes candidates with demonstrably incompatible arity (falling back to Groovy's implicit-null
 * single reference parameter call only when no ordinary arity match exists), then for each static
 * receiver scope collapses true overrides and rejects unresolved overload or diamond ties.
 */
internal fun resolveMethodCall(
    call: MethodCallExpression,
    candidates: List<MethodNode>,
    visitor: GroovyAstModel,
): MethodNode? {
    val reachable = candidates.filter { call.mayCall(it, visitor) }
    if (reachable.isEmpty()) return null
    val module = reachable.firstNotNullOfOrNull { it.ownerClass()?.module }
    val args = callArgumentsOf(call.arguments)
    val resolution = call.staticReceiverScopes(visitor)
        .firstNotNullOfOrNull { scope -> resolveInScope(args, scope, reachable, module) }
        ?: selectByArity(args, reachable).takeIf { it.isNotEmpty() }?.let(::uniqueResolution)
    return (resolution as? ScopeResolution.Unique)?.method
}

/**
 * Selects the best matching static method declaration for a compiler-rewritten [StaticMethodCallExpression]
 * among [candidates] in the same file. Returns null when the call targets a class outside the file or when
 * overload resolution is ambiguous, so downstream resolution strategies can handle external targets.
 */
internal fun resolveStaticMethodCall(call: StaticMethodCallExpression, candidates: List<MethodNode>): MethodNode? {
    val ownerType = call.ownerType ?: return null
    val reachable = candidates.filter { candidate ->
        candidate.isStatic && candidate.ownerClass()?.let(ownerType::matchesOwner) == true
    }
    if (reachable.isEmpty()) return null
    val module = reachable.firstNotNullOfOrNull { it.ownerClass()?.module }
    val args = callArgumentsOf(call.arguments)
    val resolution = resolveInScope(args, traitOrSelf(ownerType), reachable, module)
        ?: selectByArity(args, reachable).takeIf { it.isNotEmpty() }?.let(::uniqueResolution)
    return (resolution as? ScopeResolution.Unique)?.method
}

private fun selectByArity(args: List<ASTNode>, candidates: List<MethodNode>): List<MethodNode> {
    val arityMatching = candidates.filter { acceptsArguments(args, it) }
    return if (arityMatching.isEmpty() && args.isEmpty()) {
        candidates.filter { it.acceptsImplicitNullArgument() }
    } else {
        arityMatching
    }
}

private sealed interface ScopeResolution {
    data class Unique(val method: MethodNode) : ScopeResolution

    data object Ambiguous : ScopeResolution
}

/**
 * Resolves [reachable] within a single receiver [scope]: collects all candidates reachable via the
 * class/superclass chain or interfaces, applies ordinary arity matching with per-scope implicit-null
 * fallback, collapses only true overrides (never preferring a distinct overload merely because its
 * declaring class is nearer), and returns [ScopeResolution.Ambiguous] on any remaining tie so callers
 * stop instead of falling through to an outer scope.
 */
private fun resolveInScope(
    args: List<ASTNode>,
    scope: ClassNode,
    reachable: List<MethodNode>,
    module: ModuleNode?,
): ScopeResolution? {
    val resolvedModule = scope.module ?: module
    val classChain = resolvedClassChain(scope, resolvedModule)
    val classRank = classChain.withIndex().associate { (index, type) -> type.name to index }
    val reachableInterfaces = resolvedReachableInterfaces(classChain, resolvedModule)
    val inScope = reachable.filter { candidate ->
        val ownerName = candidate.ownerClass()?.name ?: return@filter false
        ownerName in classRank || ownerName in reachableInterfaces
    }
    val matching = selectByArity(args, inScope)
    if (matching.isEmpty()) return null
    val argCount = args.size.takeUnless { args.any { it is SpreadExpression } }
    val concreteTraitKeys = matching.asSequence()
        .filter { it.isTraitHelper && it.lineNumber > 0 }
        .mapNotNull { helper -> helper.ownerClass()?.name?.let { Triple(it, helper.lineNumber, helper.columnNumber) } }
        .toSet()
    val context = OverrideContext(classRank, resolvedModule, argCount, concreteTraitKeys)
    val surviving = matching.filter { candidate ->
        matching.none { other -> other !== candidate && other.overrides(candidate, context) }
    }
    return uniqueResolution(surviving)
}

/**
 * Collapses Groovy's split representation of a single trait method (the interface method on `T` and its
 * static body on `T$Trait$Helper` at the same source position) into one logical declaration while still
 * treating distinct overloads or diamond ties as [ScopeResolution.Ambiguous].
 */
private fun uniqueResolution(candidates: List<MethodNode>): ScopeResolution {
    candidates.singleOrNull()?.let { return ScopeResolution.Unique(it) }
    val isTraitPair = candidates.any { it.isTraitHelper } &&
        candidates.all { it.lineNumber > 0 } &&
        candidates.map { Triple(it.ownerClass()?.name, it.lineNumber, it.columnNumber) }.toSet().size == 1
    return if (isTraitPair) {
        // Prefer the trait declaration over its synthetic helper so the result does not depend on candidate order.
        ScopeResolution.Unique(candidates.firstOrNull { !it.isTraitHelper } ?: candidates.first())
    } else {
        ScopeResolution.Ambiguous
    }
}

private fun callArgumentsOf(raw: Expression?): List<ASTNode> = when (raw) {
    null -> emptyList()
    is TupleExpression -> raw.expressions.orEmpty()
    else -> listOf(raw)
}

private fun acceptsArguments(args: List<ASTNode>, method: MethodNode): Boolean {
    if (args.any { it is SpreadExpression }) return true
    val params = method.callableParameters()
    val hasVarargs = params.lastOrNull()?.type?.isArray == true
    val minArgs = if (hasVarargs) {
        params.dropLast(1).count { !it.hasInitialExpression() }
    } else {
        params.count { !it.hasInitialExpression() }
    }
    val maxArgs = if (hasVarargs) Int.MAX_VALUE else params.size
    return args.size in minArgs..maxArgs
}

private fun MethodNode.acceptsImplicitNullArgument(): Boolean {
    val param = callableParameters().singleOrNull() ?: return false
    return !ClassHelper.isPrimitiveType(param.type)
}

/**
 * False when this call cannot reach [method]: its receiver (including `this` and implicit-this
 * resolved from the enclosing class) has a known static type that is not the method's class, a subclass,
 * or an implementor of its interface/trait (`"x".size()` does not call a `size()` declared in this file,
 * and `this.helper()` in `B` does not call `A.helper()`). Spread calls, dynamically typed receivers
 * (`def x`), and unresolved receiver types are given the benefit of the doubt.
 */
private fun MethodCallExpression.mayCall(method: MethodNode, visitor: GroovyAstModel): Boolean {
    val owner = method.ownerClass() ?: return true
    val receiver = objectExpression
    val isThisReceiver = receiver is VariableExpression && receiver.isThisExpression
    return when {
        isSpreadSafe -> true // `list*.m()` calls m on each element, whatever the list's type
        isImplicitThis -> implicitSelfMayReach(owner, visitor)
        isThisReceiver -> explicitThisMayReach(owner, visitor)
        else -> explicitReceiverMayReach(receiver.type, owner)
    }
}

private fun MethodCallExpression.implicitSelfMayReach(owner: ClassNode, visitor: GroovyAstModel): Boolean {
    val enclosing = enclosingClassForCall(this, visitor) ?: return true
    // Implicit-this in an inner/anonymous class can reach enclosing outer classes as well as its own hierarchy.
    return enclosingScopes(enclosing).any { it.matchesOwner(owner) }
}

private fun MethodCallExpression.explicitThisMayReach(owner: ClassNode, visitor: GroovyAstModel): Boolean {
    val enclosing = enclosingClassForCall(this, visitor) ?: return true
    return enclosingThisScopes(this, enclosing, visitor).any { it.matchesOwner(owner) }
}

private fun explicitReceiverMayReach(type: ClassNode?, owner: ClassNode): Boolean = when {
    type == null -> true
    ClassHelper.isDynamicTyped(type) || type == ClassHelper.OBJECT_TYPE -> true
    else -> type.matchesOwner(owner)
}

private fun MethodCallExpression.staticReceiverScopes(visitor: GroovyAstModel): Sequence<ClassNode> {
    val receiver = objectExpression
    val isThisReceiver = receiver is VariableExpression && receiver.isThisExpression
    return when {
        isSpreadSafe -> emptySequence()
        isImplicitThis -> enclosingClassForCall(this, visitor)?.let(::enclosingScopes).orEmpty()
        isThisReceiver -> enclosingClassForCall(this, visitor)?.let { enclosingThisScopes(this, it, visitor) }.orEmpty()
        else ->
            receiver.type
                ?.takeUnless { ClassHelper.isDynamicTyped(it) || it == ClassHelper.OBJECT_TYPE }
                ?.let { sequenceOf(traitOrSelf(it)) }
                .orEmpty()
    }
}

private fun enclosingScopes(start: ClassNode): Sequence<ClassNode> = sequence {
    val visited = Collections.newSetFromMap(IdentityHashMap<ClassNode, Boolean>())
    var current: ClassNode? = start
    while (current != null && visited.add(current)) {
        yield(traitOrSelf(current))
        current = current.outerClass
    }
}

/**
 * Enclosing instance scopes reachable via explicit `this`: starts at the innermost enclosing class
 * and walks outward only across non-static inner-class boundaries (and not from a static method).
 */
private fun enclosingThisScopes(
    call: MethodCallExpression,
    start: ClassNode,
    visitor: GroovyAstModel,
): Sequence<ClassNode> {
    if (enclosingMethodForCall(call, visitor)?.isStatic == true) {
        return sequenceOf(traitOrSelf(start))
    }
    return sequence {
        val visited = Collections.newSetFromMap(IdentityHashMap<ClassNode, Boolean>())
        var current: ClassNode? = start
        while (current != null && visited.add(current)) {
            val normalized = traitOrSelf(current)
            yield(normalized)
            if (Modifier.isStatic(normalized.modifiers) || normalized.isInterface) break
            current = normalized.outerClass
        }
    }
}

/**
 * Resolves the enclosing class for a call expression, guarding against parent cycles without a small depth cap
 * so calls nested inside closures and control-flow blocks still find their enclosing class.
 */
private fun enclosingClassForCall(node: ASTNode, visitor: GroovyAstModel): ClassNode? {
    val visited = Collections.newSetFromMap(IdentityHashMap<ASTNode, Boolean>())
    var current = visitor.getParent(node)
    var found: ClassNode? = null
    while (current != null && found == null && visited.add(current)) {
        found = when (current) {
            is ClassNode -> current
            is MethodNode -> current.declaringClass
            is ModuleNode -> current.classes.firstOrNull { it.isScriptSafe() }
            else -> null
        }
        current = visitor.getParent(current)
    }
    return found
}

private fun enclosingMethodForCall(node: ASTNode, visitor: GroovyAstModel): MethodNode? {
    val visited = Collections.newSetFromMap(IdentityHashMap<ASTNode, Boolean>())
    var current = visitor.getParent(node)
    while (current != null && visited.add(current)) {
        if (current is MethodNode) return current
        if (current is ClassNode) return null
        current = visitor.getParent(current)
    }
    return null
}
