// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.rename

import com.github.albertocavalcante.groovyparser.api.internal.ast.InterfaceWalk
import com.github.albertocavalcante.groovyparser.api.internal.ast.allInterfacesChecked
import com.github.albertocavalcante.groovyparser.api.internal.ast.hasCyclicSuperClassChain
import com.github.albertocavalcante.groovyparser.api.internal.ast.implementsInterfaceSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.isDerivedFromSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.isScriptSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.superClassChain
import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.InnerClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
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

/** Reject destination names that would introduce a same-class overload or hierarchy/enclosing collision. */
internal fun RenameProvider.RenameTarget.hasSafeDestinationMethodName(newName: String): Boolean {
    val method = definition as? MethodNode ?: return true
    if (method.isConstructor || newName == method.name) return true
    val ownerClass = method.declaringClass ?: return false
    val hasSameClassConflict = ownerClass.getDeclaredMethods(newName).any { it !== method }
    return !hasSameClassConflict &&
        !ownerClass.hasHierarchyConflict(newName) &&
        !compiled.parseResult.hasDestinationCallConflict(documentUri, method, newName)
}

// A superclass, subclass, overload, interface, or enclosing/nested class may require or shadow the spelling.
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
            hasModuleInterfaceConflict(owner, moduleClasses, methodName) ||
            hasEnclosingOrNestedConflict(owner, moduleClasses, methodName)
    if (hasLocalConflict) return true
    val parents = superClassChain().toList()
    if (parents.any { it.getDeclaredMethods(methodName).isNotEmpty() }) return true
    val hierarchyMembers = moduleClasses.filter {
        it.isDerivedFromSafe(this) || it.implementsInterfaceSafe(this)
    }
    return hierarchyMembers.hasHierarchyMemberConflict(owner, methodName) ||
        (parents + hierarchyMembers).any { !it.hasNoInterfaceConflict(owner, methodName) }
}

private fun ClassNode.hasEnclosingOrNestedConflict(
    owner: ClassNode,
    moduleClasses: List<ClassNode>,
    methodName: String,
): Boolean {
    val enclosingConflict = enclosingClasses(this).any {
        !traitOrSelf(it).isSameTypeAs(owner) && it.hasMethodInTypeHierarchy(methodName)
    }
    if (enclosingConflict) return true
    return moduleClasses.any { candidate ->
        !traitOrSelf(candidate).isSameTypeAs(owner) &&
            enclosingClasses(candidate).any { traitOrSelf(it).isSameTypeAs(owner) } &&
            candidate.hasMethodInTypeHierarchy(methodName)
    }
}

private fun ClassNode.hasMethodInTypeHierarchy(methodName: String): Boolean {
    if (getDeclaredMethods(methodName).isNotEmpty() || hasCyclicSuperClassChain()) return true
    val parents = superClassChain().toList()
    if (parents.any { it.getDeclaredMethods(methodName).isNotEmpty() }) return true
    return (listOf(this) + parents).any { type ->
        val walk = type.allInterfacesChecked()
        walk !is InterfaceWalk.Complete || walk.interfaces.any { it.getDeclaredMethods(methodName).isNotEmpty() }
    }
}

private fun enclosingClasses(start: ClassNode): Sequence<ClassNode> = sequence {
    val visited = Collections.newSetFromMap(IdentityHashMap<ClassNode, Boolean>())
    var current: ClassNode? = start.outerClass
    while (current != null && visited.add(current)) {
        yield(current)
        current = current.outerClass
    }
}

private fun ClassNode.hasModuleInterfaceConflict(
    owner: ClassNode,
    moduleClasses: List<ClassNode>,
    methodName: String,
): Boolean {
    // A non-final class can be subclassed in another file to satisfy a same-module interface contract.
    if (owner.isInterface || Modifier.isFinal(owner.modifiers)) return false
    return moduleClasses.any {
        !it.isSameTypeAs(owner) && it.isInterface && it.declaresOrInheritsMethod(methodName)
    }
}

private fun ClassNode.declaresOrInheritsMethod(methodName: String): Boolean {
    if (getDeclaredMethods(methodName).isNotEmpty()) return true
    return when (val walk = allInterfacesChecked()) {
        is InterfaceWalk.Complete -> walk.interfaces.any { it.getDeclaredMethods(methodName).isNotEmpty() }
        is InterfaceWalk.Truncated -> true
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

internal fun outerClassScopes(start: ClassNode): Sequence<ClassNode> = sequence {
    val visited = Collections.newSetFromMap(IdentityHashMap<ClassNode, Boolean>())
    var current: ClassNode? = start
    while (current != null && visited.add(current)) {
        yield(current)
        current = current.outerClass
    }
}

internal fun enclosingClassForBinding(node: ASTNode, astModel: GroovyAstModel): ClassNode? {
    val visited = Collections.newSetFromMap(IdentityHashMap<ASTNode, Boolean>())
    var current = astModel.getParent(node)
    var found: ClassNode? = null
    while (current != null && found == null && visited.add(current)) {
        found = when (current) {
            is ClassNode -> current
            is MethodNode -> current.declaringClass
            is ModuleNode -> current.classes.firstOrNull { it.isScriptSafe() }
            else -> null
        }
        current = astModel.getParent(current)
    }
    return found?.let(::traitOrSelf)
}
