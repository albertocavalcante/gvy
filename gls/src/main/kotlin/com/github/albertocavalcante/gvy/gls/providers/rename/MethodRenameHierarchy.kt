// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.rename

import com.github.albertocavalcante.groovyparser.api.internal.ast.InterfaceWalk
import com.github.albertocavalcante.groovyparser.api.internal.ast.allInterfacesChecked
import com.github.albertocavalcante.groovyparser.api.internal.ast.hasCyclicSuperClassChain
import com.github.albertocavalcante.groovyparser.api.internal.ast.implementsInterfaceSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.isDerivedFromSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.superClassChain
import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.InnerClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.expr.ClosureExpression
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap

private val GROOVY_OBJECT_METHODS = setOf(
    "invokeMethod",
    "getProperty",
    "setProperty",
    "getMetaClass",
    "setMetaClass",
)

/** Reject destination names that would introduce a duplicate signature or hierarchy collision. */
internal fun RenameProvider.RenameTarget.hasSafeDestinationMethodName(newName: String): Boolean {
    val method = definition as? MethodNode ?: return true
    if (method.isConstructor || newName == method.name) return true
    val ownerClass = method.declaringClass ?: return false
    val candidateSignatures = method.expandedParameterSignatures().toSet()
    val hasSameClassCollision = ownerClass.getDeclaredMethods(newName).any { existing ->
        existing !== method && existing.expandedParameterSignatures().any { it in candidateSignatures }
    }
    return !hasSameClassCollision && !ownerClass.hasHierarchyConflict(newName)
}

// A superclass, subclass, overload, or interface may require the spelling or prevent disambiguation.
internal fun MethodNode.hasIndependentName(): Boolean {
    val ownerClass = declaringClass ?: return false
    if (ownerClass.getDeclaredMethods(name).size > 1) return false
    return !ownerClass.hasHierarchyConflict(name)
}

private fun ClassNode.hasHierarchyConflict(methodName: String): Boolean {
    val moduleClasses = module?.classes ?: return true
    val owner = redirect()
    val hasGroovyObjectConflict = isPrimaryClassNode && !isInterface && methodName in GROOVY_OBJECT_METHODS
    val hasLocalConflict =
        hasCyclicSuperClassChain() ||
            hasGroovyObjectConflict ||
            hasModuleInterfaceConflict(owner, moduleClasses, methodName)
    if (hasLocalConflict) return true
    val parents = superClassChain().toList()
    if (parents.any { it.getDeclaredMethods(methodName).isNotEmpty() }) return true
    val hierarchyMembers = moduleClasses.filter {
        it.isDerivedFromSafe(this) || it.implementsInterfaceSafe(this)
    }
    return hierarchyMembers.hasHierarchyMemberConflict(owner, methodName) ||
        (parents + hierarchyMembers).any { !it.hasNoInterfaceConflict(owner, methodName) }
}

private fun ClassNode.hasModuleInterfaceConflict(
    owner: ClassNode,
    moduleClasses: List<ClassNode>,
    methodName: String,
): Boolean {
    // A non-final class can be subclassed in another file to satisfy a same-module interface contract.
    if (owner.isInterface || Modifier.isFinal(owner.modifiers)) return false
    return moduleClasses.any {
        !it.isSameTypeAs(owner) && it.isInterface && it.getDeclaredMethods(methodName).isNotEmpty()
    }
}

private fun List<ClassNode>.hasHierarchyMemberConflict(owner: ClassNode, methodName: String): Boolean = any { member ->
    !member.isSameTypeAs(owner) && (
        member.getDeclaredMethods(methodName).isNotEmpty() ||
            member.hasCyclicSuperClassChain() ||
            member.superClassChain().any {
                !it.isSameTypeAs(owner) && it.getDeclaredMethods(methodName).isNotEmpty()
            }
        )
}

private fun ClassNode.hasNoInterfaceConflict(owner: ClassNode, methodName: String): Boolean {
    val walk = allInterfacesChecked()
    return walk is InterfaceWalk.Complete &&
        walk.interfaces.none { !it.isSameTypeAs(owner) && it.getDeclaredMethods(methodName).isNotEmpty() }
}

private fun ClassNode.isSameTypeAs(other: ClassNode): Boolean = redirect() === other.redirect() || name == other.name

private fun MethodNode.expandedParameterSignatures(): List<List<String>> {
    val params = parameters.orEmpty().toList()
    val full = params.map { it.type.erasedParameterTypeName() }
    val defaultIndices = params.indices.filter { params[it].hasInitialExpression() }
    if (defaultIndices.isEmpty()) return listOf(full)
    val signatures = mutableListOf(full)
    val dropped = HashSet<Int>()
    for (index in defaultIndices.asReversed()) {
        dropped.add(index)
        signatures.add(params.indices.filterNot(dropped::contains).map { params[it].type.erasedParameterTypeName() })
    }
    return signatures
}

private fun ClassNode.erasedParameterTypeName(): String =
    if (ClassHelper.isDynamicTyped(this)) ClassHelper.OBJECT_TYPE.name else redirect().name

internal fun traitOrSelf(type: ClassNode): ClassNode =
    if (type.name.endsWith("\$Trait\$Helper")) (type as? InnerClassNode)?.outerClass ?: type else type

internal fun isEnclosedInClosure(node: ASTNode, astModel: GroovyAstModel): Boolean {
    val visited = Collections.newSetFromMap(IdentityHashMap<ASTNode, Boolean>())
    var current = astModel.getParent(node)
    while (current != null && visited.add(current)) {
        if (current is ClosureExpression) return true
        if (current is ClassNode) return false
        current = astModel.getParent(current)
    }
    return false
}

internal fun nonStaticOuterClassScopes(start: ClassNode): Sequence<ClassNode> = sequence {
    val visited = Collections.newSetFromMap(IdentityHashMap<ClassNode, Boolean>())
    var current: ClassNode? = start
    while (current != null && visited.add(current)) {
        val normalized = traitOrSelf(current)
        yield(normalized)
        if (Modifier.isStatic(normalized.modifiers) || normalized.isInterface) break
        current = normalized.outerClass
    }
}
