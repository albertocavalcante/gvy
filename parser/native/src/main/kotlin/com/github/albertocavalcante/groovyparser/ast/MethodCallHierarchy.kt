// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.InnerClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.transform.trait.Traits
import java.util.Collections
import java.util.IdentityHashMap

private val TRAIT_SELF_PARAMETERS = setOf("\$self", "\$static\$self")

internal val MethodNode.isTraitHelper: Boolean
    get() = declaringClass?.name?.endsWith("\$Trait\$Helper") == true

internal fun MethodNode.ownerClass(): ClassNode? = declaringClass?.let(::traitOrSelf)

/** A trait's method bodies live in `T$Trait$Helper`; callers reach them through the trait `T`. */
internal fun traitOrSelf(type: ClassNode): ClassNode =
    if (type.name.endsWith("\$Trait\$Helper")) (type as? InnerClassNode)?.outerClass ?: type else type

internal fun MethodNode.callableParameters(): List<Parameter> {
    val params = parameters.orEmpty().toList()
    return if (isTraitHelper && params.firstOrNull()?.name in TRAIT_SELF_PARAMETERS) {
        params.drop(1)
    } else {
        params
    }
}

internal data class OverrideContext(
    val classRank: Map<String, Int>,
    val module: ModuleNode?,
    val argCount: Int?,
    val concreteTraitKeys: Set<Triple<String, Int, Int>>,
)

internal fun MethodNode.overrides(other: MethodNode, context: OverrideContext): Boolean {
    val subOwner = ownerClass() ?: return false
    val supOwner = other.ownerClass() ?: return false
    if (subOwner.name == supOwner.name) return false
    return isStrictlyMoreSpecific(this, other, subOwner, supOwner, context) &&
        overridesSignatureOf(other, context.argCount)
}

private fun MethodNode.isConcreteTrait(owner: ClassNode, concreteTraitKeys: Set<Triple<String, Int, Int>>): Boolean {
    if (isTraitHelper) return true
    if (Traits.isTrait(owner) && !isAbstract) return true
    return lineNumber > 0 && Triple(owner.name, lineNumber, columnNumber) in concreteTraitKeys
}

private fun isStrictlyMoreSpecific(
    subMethod: MethodNode,
    supMethod: MethodNode,
    subOwner: ClassNode,
    supOwner: ClassNode,
    context: OverrideContext,
): Boolean {
    val subTrait = subMethod.isConcreteTrait(subOwner, context.concreteTraitKeys)
    val supTrait = supMethod.isConcreteTrait(supOwner, context.concreteTraitKeys)
    val subAbstract = subMethod.isAbstract && !subTrait
    val supAbstract = supMethod.isAbstract && !supTrait
    if (subAbstract && !supAbstract) return false
    val subRank = context.classRank[subOwner.name]
    val supRank = context.classRank[supOwner.name]
    return when {
        subRank != null && supRank != null -> subRank < supRank
        subRank != null ->
            subOwner.overridesInterfaceMethod(supOwner, subAbstract, supAbstract, supTrait, context.module)
        supRank != null ->
            !subAbstract && subOwner.overridesClassMethod(supOwner, supAbstract, subTrait, context.module)
        else -> subOwner.implementsInterfaceInModule(supOwner, context.module)
    }
}

private fun ClassNode.overridesInterfaceMethod(
    supOwner: ClassNode,
    subAbstract: Boolean,
    supAbstract: Boolean,
    supTrait: Boolean,
    module: ModuleNode?,
): Boolean = implementsInterfaceInModule(supOwner, module) || (!subAbstract && (supAbstract || !supTrait))

private fun ClassNode.overridesClassMethod(
    supOwner: ClassNode,
    supAbstract: Boolean,
    subTrait: Boolean,
    module: ModuleNode?,
): Boolean = supAbstract || (subTrait && !supOwner.implementsInterfaceInModule(this, module))

private fun MethodNode.overridesSignatureOf(superMethod: MethodNode, argCount: Int?): Boolean {
    val subSignatures = expandedParameterSignatures()
    val superSignatures = superMethod.expandedParameterSignatures()
    if (superSignatures.all { it in subSignatures }) return true
    if (argCount == null) return false
    val superAtArity = superSignatures.filter { it.size == argCount }
    return superAtArity.isNotEmpty() && superAtArity.all { it in subSignatures }
}

private fun MethodNode.expandedParameterSignatures(): List<List<String>> {
    val params = callableParameters()
    val full = params.map { it.type.erasedTypeName() }
    val defaultIndices = params.indices.filter { params[it].hasInitialExpression() }
    if (defaultIndices.isEmpty()) return listOf(full)
    // Groovy generates one synthetic overload per default parameter dropped right-to-left.
    val signatures = mutableListOf(full)
    val dropped = HashSet<Int>()
    for (index in defaultIndices.asReversed()) {
        dropped.add(index)
        signatures.add(params.indices.filterNot(dropped::contains).map { params[it].type.erasedTypeName() })
    }
    return signatures
}

private fun ClassNode.erasedTypeName(): String =
    if (ClassHelper.isDynamicTyped(this)) ClassHelper.OBJECT_TYPE.name else redirect().name

internal fun resolvedClassChain(start: ClassNode, module: ModuleNode?): List<ClassNode> {
    val chain = mutableListOf<ClassNode>()
    val seen = Collections.newSetFromMap(IdentityHashMap<ClassNode, Boolean>())
    val seenNames = HashSet<String>()
    var current: ClassNode? = start.resolveInModule(module)
    while (current != null && seen.add(current) && seenNames.add(current.name)) {
        chain.add(current)
        current = current.superClass?.resolveInModule(module)
    }
    return chain
}

internal fun resolvedReachableInterfaces(classChain: List<ClassNode>, module: ModuleNode?): Set<String> {
    val seen = HashSet<String>()
    val queue = ArrayDeque<ClassNode>()
    fun enqueue(raw: ClassNode) {
        val resolved = raw.resolveInModule(module)
        if (seen.add(resolved.name)) {
            queue.addLast(resolved)
        }
    }
    for (cls in classChain) {
        if (cls.isInterface) enqueue(cls)
        cls.interfaces.orEmpty().forEach(::enqueue)
    }
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        current.interfaces.orEmpty().forEach(::enqueue)
    }
    return seen
}

private fun ClassNode.implementsInterfaceInModule(target: ClassNode, module: ModuleNode?): Boolean =
    implementsInterfaceSafe(target) ||
        target.name in resolvedReachableInterfaces(resolvedClassChain(this, module), module)

internal fun ClassNode.matchesOwner(owner: ClassNode): Boolean {
    val module = this.module ?: owner.module
    val chain by lazy { resolvedClassChain(this, module) }
    val matchesHierarchy =
        name == owner.name ||
            isDerivedFromSafe(owner) ||
            implementsInterfaceSafe(owner) ||
            chain.any { it.name == owner.name } ||
            (owner.isInterface && owner.name in resolvedReachableInterfaces(chain, module))
    // Files that only reached CONVERSION leave an unresolved placeholder, named as written in source
    // (`C`, not `p.C`); compare simple names then rather than dropping the call. Only for a
    // placeholder: isResolved is false for every class compiled from source, so testing it alone
    // would match `Y.Inner` calls against `X.Inner.m`.
    val matchesPlaceholder = isUnresolvedPlaceholder() &&
        nameWithoutPackage.substringAfterLast('$') == owner.nameWithoutPackage.substringAfterLast('$')
    return matchesHierarchy || matchesPlaceholder
}

/**
 * Resolves an unresolved superclass/interface placeholder (common at CONVERSION) against unambiguous
 * declarations in [module] using exact FQN, explicit imports, same-package, and star-import context.
 */
private fun ClassNode.resolveInModule(module: ModuleNode?): ClassNode {
    if (!isUnresolvedPlaceholder() || module == null) return this
    val moduleClasses = module.classes.orEmpty()
    if (moduleClasses.isEmpty()) return this
    val rawName = name
    val matchingImports = module.imports.orEmpty().filter { it.alias == rawName }
    return when {
        matchingImports.isNotEmpty() -> {
            val importedName = matchingImports.mapNotNull { it.className }.distinct().singleOrNull()
            importedName?.let { target -> moduleClasses.singleOrNull { it.name == target } } ?: this
        }
        moduleClasses.singleOrNull { it.name == rawName } != null ->
            moduleClasses.single { it.name == rawName }
        '.' in rawName -> this
        else -> resolveUnqualifiedInModule(rawName, module, moduleClasses) ?: this
    }
}

private fun resolveUnqualifiedInModule(
    rawName: String,
    module: ModuleNode,
    moduleClasses: List<ClassNode>,
): ClassNode? {
    val pkg = module.packageName.orEmpty().removeSuffix(".")
    val samePackageName = if (pkg.isEmpty()) rawName else "$pkg.$rawName"
    moduleClasses.singleOrNull { it.name == samePackageName }?.let { return it }
    val starCandidates = module.starImports.orEmpty()
        .mapNotNull { it.packageName?.removeSuffix(".") }
        .mapNotNull { starPkg ->
            val qualified = if (starPkg.isEmpty()) rawName else "$starPkg.$rawName"
            moduleClasses.singleOrNull { it.name == qualified }
        }
        .distinctBy { it.name }
    return starCandidates.singleOrNull()
}

/** A type the compiler has not resolved yet: no redirect to a real class, not compiled from source. */
private fun ClassNode.isUnresolvedPlaceholder(): Boolean = redirect() === this && !isPrimaryClassNode && !isResolved
