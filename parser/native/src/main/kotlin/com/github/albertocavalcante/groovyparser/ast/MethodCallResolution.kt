// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.InnerClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.SpreadExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import java.util.Collections
import java.util.IdentityHashMap

private val TRAIT_SELF_PARAMETERS = setOf("\$self", "\$static\$self")

/**
 * Selects the best matching method declaration for [call] among [candidates] in the same file.
 * `super.m()` calls are routed to [resolveSuperMethod] before calling this helper.
 * Excludes candidates with demonstrably incompatible arity, then for each static receiver scope
 * (starting at the receiver class before advancing to enclosing `outerClass` scopes) ranks
 * class/superclass declarations first and reachable interface declarations second. Ties within
 * the same rank return null rather than picking arbitrarily.
 */
internal fun resolveMethodCall(
    call: MethodCallExpression,
    candidates: List<MethodNode>,
    visitor: GroovyAstModel,
): MethodNode? {
    val matching = candidates.filter { call.mayCall(it, visitor) && call.acceptsArguments(it) }
    if (matching.size <= 1) return matching.firstOrNull()
    val scopes = call.staticReceiverScopes(visitor).toList()
    val resolution = if (scopes.isEmpty()) {
        uniqueResolution(matching)
    } else {
        scopes.firstNotNullOfOrNull { scope -> resolveInScope(scope, matching) }
    }
    return (resolution as? ScopeResolution.Unique)?.method
}

private sealed interface ScopeResolution {
    data class Unique(val method: MethodNode) : ScopeResolution

    data object Ambiguous : ScopeResolution
}

/**
 * Resolves [matching] within a single receiver [scope]: walks the class/superclass chain first,
 * then reachable interfaces (preferring the most specific subinterface). Returns [ScopeResolution.Ambiguous]
 * on an unresolved tie within a rank so callers stop instead of falling through to an outer scope.
 */
private fun resolveInScope(scope: ClassNode, matching: List<MethodNode>): ScopeResolution? {
    val classChain = (sequenceOf(scope) + scope.superClassChain()).toList()
    for (type in classChain) {
        val atClass = matching.filter { it.ownerClass()?.name == type.name }
        if (atClass.isNotEmpty()) {
            return uniqueResolution(atClass)
        }
    }
    return resolveInInterfaces(classChain, matching)
}

private fun resolveInInterfaces(classChain: List<ClassNode>, matching: List<MethodNode>): ScopeResolution? {
    val reachable = reachableInterfaces(classChain)
    val interfaceCandidates = matching.filter { candidate ->
        val owner = candidate.ownerClass()
        owner != null && owner.name in reachable
    }
    if (interfaceCandidates.isEmpty()) return null
    val owners = interfaceCandidates.mapNotNull { it.ownerClass() }
    val mostSpecific = interfaceCandidates.filter { candidate ->
        val owner = candidate.ownerClass() ?: return@filter false
        owners.none { other -> other.name != owner.name && other.implementsInterfaceSafe(owner) }
    }
    return uniqueResolution(mostSpecific)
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

private fun reachableInterfaces(classChain: List<ClassNode>): Set<String> {
    val seen = HashSet<String>()
    val queue = ArrayDeque<ClassNode>()
    for (cls in classChain) {
        if (cls.isInterface && seen.add(cls.name)) {
            queue.addLast(cls)
        }
        for (iface in cls.interfaces.orEmpty()) {
            if (seen.add(iface.name)) {
                queue.addLast(iface)
            }
        }
    }
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        for (parent in current.interfaces.orEmpty()) {
            if (seen.add(parent.name)) {
                queue.addLast(parent)
            }
        }
    }
    return seen
}

private fun MethodCallExpression.acceptsArguments(method: MethodNode): Boolean {
    val args = when (val raw = arguments) {
        null -> emptyList()
        is TupleExpression -> raw.expressions.orEmpty()
        else -> listOf(raw)
    }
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

private fun MethodNode.callableParameters(): List<Parameter> {
    val params = parameters.orEmpty().toList()
    return if (isTraitHelper && params.firstOrNull()?.name in TRAIT_SELF_PARAMETERS) {
        params.drop(1)
    } else {
        params
    }
}

private val MethodNode.isTraitHelper: Boolean
    get() = declaringClass?.name?.endsWith("\$Trait\$Helper") == true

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
        isThisReceiver -> {
            val enclosing = enclosingClassForCall(this, visitor)?.let(::traitOrSelf)
            enclosing == null || enclosing.matchesOwner(owner)
        }
        else -> explicitReceiverMayReach(receiver.type, owner)
    }
}

private fun MethodCallExpression.implicitSelfMayReach(owner: ClassNode, visitor: GroovyAstModel): Boolean {
    val enclosing = enclosingClassForCall(this, visitor) ?: return true
    // Implicit-this in an inner/anonymous class can reach enclosing outer classes as well as its own hierarchy.
    return enclosingScopes(enclosing).any { it.matchesOwner(owner) }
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
        isThisReceiver -> enclosingClassForCall(this, visitor)?.let { sequenceOf(traitOrSelf(it)) }.orEmpty()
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

private fun ClassNode.matchesOwner(owner: ClassNode): Boolean = name == owner.name ||
    isDerivedFromSafe(owner) ||
    implementsInterfaceSafe(owner) ||
    // Files that only reached CONVERSION leave an unresolved placeholder, named as written in source
    // (`C`, not `p.C`); compare simple names then rather than dropping the call. Only for a
    // placeholder: isResolved is false for every class compiled from source, so testing it alone
    // would match `Y.Inner` calls against `X.Inner.m`.
    (
        isUnresolvedPlaceholder() &&
            nameWithoutPackage.substringAfterLast('$') == owner.nameWithoutPackage.substringAfterLast('$')
        )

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

private fun MethodNode.ownerClass(): ClassNode? = declaringClass?.let(::traitOrSelf)

/** A trait's method bodies live in `T$Trait$Helper`; callers reach them through the trait `T`. */
private fun traitOrSelf(type: ClassNode): ClassNode =
    if (type.name.endsWith("\$Trait\$Helper")) (type as? InnerClassNode)?.outerClass ?: type else type

/** A type the compiler has not resolved yet: no redirect to a real class, not compiled from source. */
private fun ClassNode.isUnresolvedPlaceholder(): Boolean = redirect() === this && !isPrimaryClassNode && !isResolved
