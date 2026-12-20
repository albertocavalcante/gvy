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
import com.github.albertocavalcante.groovyparser.ast.resolveToDefinition
import com.github.albertocavalcante.groovyparser.ast.types.Position
import com.github.albertocavalcante.gvy.semantics.TypeStringUtils
import com.github.albertocavalcante.gvy.semantics.db.OccurrenceRole
import com.github.albertocavalcante.gvy.semantics.db.SemanticDocumentBuilder
import com.github.albertocavalcante.nativeapi.ParseResult
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.CastExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import java.lang.reflect.Modifier
import java.net.URI
import java.util.Collections
import java.util.IdentityHashMap

/** Groovy may put the synthetic receiver, the selector or the call itself under the cursor. */
internal fun ParseResult.renameNodeAt(target: ASTNode, cursor: Position): ASTNode? {
    val call = implicitCall(target) ?: return target
    val selector = call.method
    val onSelector = cursor.line + 1 == selector.lineNumber &&
        cursor.character + 1 in selector.columnNumber until selector.lastColumnNumber
    if (!onSelector || call.methodAsString == null) return null
    return call.resolveToDefinition(astModel, symbolTable, strict = false) as? MethodNode
}

private fun ParseResult.implicitCall(target: ASTNode): MethodCallExpression? =
    methodCallAt(target)?.takeIf { it.isImplicitThis }

private fun ParseResult.methodCallAt(target: ASTNode): MethodCallExpression? = when (target) {
    is MethodCallExpression -> target
    else -> (astModel.getParent(target) as? MethodCallExpression)?.takeIf { call ->
        call.method === target || (call.isImplicitThis && call.objectExpression === target)
    }
}

/** Require the same evidence from the declaration as from a call. */
internal fun RenameProvider.RenameTarget.hasSafeMethodBinding(): Boolean {
    val method = definition as? MethodNode ?: return true
    val parsed = compiled.parseResult
    val call = parsed.methodCallAt(node)
    val declaringClass = method.declaringClass ?: return false
    // A script's top-level methods have different ownership rules; keep their declaration path.
    if (method.isConstructor || (call == null && declaringClass.isScriptSafe())) return true
    return method.hasIndependentName() && parsed.provesCallGroup(documentUri, method, call)
}

// A superclass, subclass, overload, or interface may require the spelling or prevent disambiguation.
private fun MethodNode.hasIndependentName(): Boolean {
    val ownerClass = declaringClass ?: return false
    val moduleClasses = ownerClass.module?.classes ?: return false
    if (ownerClass.hasCyclicSuperClassChain() || ownerClass.getDeclaredMethods(name).size > 1) return false
    val parents = ownerClass.superClassChain().toList()
    if (parents.any { it.getDeclaredMethods(name).isNotEmpty() }) return false
    // A subclass or implementor may override/overload the method or satisfy a new interface with it.
    val hierarchyMembers = moduleClasses.filter {
        it.isDerivedFromSafe(ownerClass) || it.implementsInterfaceSafe(ownerClass)
    }
    val hasHierarchyConflict = hierarchyMembers.any {
        it !== ownerClass && it.getDeclaredMethods(name).isNotEmpty()
    }
    return !hasHierarchyConflict && (parents + hierarchyMembers).all { owner ->
        val walk = owner.allInterfacesChecked()
        walk is InterfaceWalk.Complete &&
            walk.interfaces.none { it !== ownerClass && it.getDeclaredMethods(name).isNotEmpty() }
    }
}

private fun ParseResult.provesCallGroup(uri: URI, method: MethodNode, call: MethodCallExpression?): Boolean {
    // An index lookup by URI could mix compilations. Use the held AST for scope and dispatch evidence.
    val builder = SemanticDocumentBuilder(ast ?: return false, uri)
    val document = builder.build()
    if (builder.hasUnresolvedIndirectUse(method.name)) return false
    val id = SemanticDocumentBuilder.createMethodSymbolId(method.declaringClass, method).id
    val resolvedCalls = document.occurrences
        .filter { it.role == OccurrenceRole.CALL }
        .groupBy({ it.range.startLine to it.range.startColumn }, { it.symbol })
    val provedForTarget = call == null || id in resolvedCalls[call.selectorStart()].orEmpty()
    return provedForTarget && checksEveryCall(uri, method, id, resolvedCalls)
}

private fun ParseResult.checksEveryCall(
    uri: URI,
    method: MethodNode,
    targetSymbolId: String,
    resolvedCalls: Map<Pair<Int, Int>, List<String>>,
): Boolean {
    // Every call with the same name must either be proved for this method with a stable receiver and
    // matched by resolveToDefinition, proved for a distinct method whose receiver cannot intersect
    // this method's owner at runtime, or have a known unrelated static receiver type.
    return astModel.getNodes(uri).asSequence().filterIsInstance<MethodCallExpression>().all { call ->
        val symbols = resolvedCalls[call.selectorStart()].orEmpty()
        when {
            call.method.text != method.name -> true
            targetSymbolId in symbols ->
                call.hasStableReceiver() &&
                    call.resolveToDefinition(astModel, symbolTable, strict = false) === method
            symbols.isNotEmpty() ->
                call.hasStableReceiver() &&
                    call.hasDisjointResolvedReceiver(method, astModel) &&
                    call.resolveToDefinition(astModel, symbolTable, strict = false) !== method
            else ->
                call.hasUnrelatedStaticReceiver(method) &&
                    call.resolveToDefinition(astModel, symbolTable, strict = false) !== method
        }
    }
}

private const val GROOVY_OBJECT = "groovy.lang.GroovyObject"

private data class KnownReceiver(val type: ClassNode, val isExactRuntimeType: Boolean)

private fun MethodCallExpression.hasDisjointResolvedReceiver(method: MethodNode, astModel: GroovyAstModel): Boolean {
    if (isSpreadSafe) return false
    val owner = method.declaringClass ?: return false
    val receivers = resolvedStaticReceivers(astModel)
    return receivers.isNotEmpty() && receivers.none { it.mayReachOwner(owner) }
}

private fun MethodCallExpression.resolvedStaticReceivers(astModel: GroovyAstModel): List<KnownReceiver> {
    val receiver = objectExpression
    val isThisReceiver = receiver is VariableExpression && receiver.isThisExpression
    val isSuperReceiver = receiver is VariableExpression && receiver.isSuperExpression
    return when {
        isImplicitThis -> enclosingClassForBinding(this, astModel)
            ?.let(::outerClassScopes)
            .orEmpty()
            .filter(::isConcreteKnownType)
            .map { KnownReceiver(it, isExactRuntimeType = false) }
            .toList()
        isThisReceiver -> listOfNotNull(
            enclosingClassForBinding(this, astModel)
                ?.takeIf(::isConcreteKnownType)
                ?.let { KnownReceiver(it, isExactRuntimeType = false) },
        )
        isSuperReceiver -> listOfNotNull(
            enclosingClassForBinding(this, astModel)
                ?.superClass
                ?.takeIf(::isConcreteKnownType)
                ?.let { KnownReceiver(it, isExactRuntimeType = false) },
        )
        receiver is ClassExpression -> listOfNotNull(
            receiver.type
                ?.takeIf(::isConcreteKnownType)
                ?.let { KnownReceiver(it, isExactRuntimeType = true) },
        )
        else -> listOfNotNull(receiver.knownStaticReceiver())
    }
}

private fun MethodCallExpression.hasUnrelatedStaticReceiver(method: MethodNode): Boolean {
    if (isImplicitThis || isSpreadSafe) return false
    val owner = method.declaringClass ?: return false
    val receiver = objectExpression.knownStaticReceiver() ?: return false
    return !receiver.mayReachOwner(owner)
}

private fun Expression.knownStaticReceiver(): KnownReceiver? {
    val exactType = exactRuntimeType()
    if (exactType != null) {
        return exactType.takeIf(::isConcreteKnownType)?.let { KnownReceiver(it, isExactRuntimeType = true) }
    }
    if (this is VariableExpression) {
        val isSelf = isThisExpression || isSuperExpression
        if (isSelf || !hasDeclaredReceiverType()) return null
    }
    return type?.takeIf(::isConcreteKnownType)?.let { KnownReceiver(it, isExactRuntimeType = false) }
}

private fun Expression.exactRuntimeType(): ClassNode? = when (this) {
    is ListExpression -> ClassHelper.make(ArrayList::class.java)
    is MapExpression -> ClassHelper.make(LinkedHashMap::class.java)
    is ConstantExpression -> type
    is ConstructorCallExpression -> type.takeUnless { isUsingAnonymousInnerClass }
    else -> null
}

private fun isConcreteKnownType(candidate: ClassNode): Boolean {
    val isDynamic = ClassHelper.isDynamicTyped(candidate) ||
        candidate == ClassHelper.OBJECT_TYPE ||
        candidate.isGenericsPlaceHolder
    val isUnresolved = candidate.redirect() === candidate && !candidate.isPrimaryClassNode && !candidate.isResolved
    return !isDynamic && !isUnresolved
}

private fun KnownReceiver.mayReachOwner(owner: ClassNode): Boolean {
    // Verifier adds GroovyObject to source classes only after the phase these ASTs come from.
    val isGroovyObjectOfSourceClass = type.name == GROOVY_OBJECT && owner.isPrimaryClassNode && !owner.isInterface
    val directMatch = isGroovyObjectOfSourceClass ||
        type.name == owner.name ||
        type.isDerivedFromSafe(owner) ||
        type.implementsInterfaceSafe(owner)
    if (directMatch || isExactRuntimeType) return directMatch
    return owner.isDerivedFromSafe(type) ||
        (type.isInterface && owner.implementsInterfaceSafe(type)) ||
        (owner.isInterface && !Modifier.isFinal(type.modifiers)) ||
        (type.isInterface && !Modifier.isFinal(owner.modifiers))
}

private fun enclosingClassForBinding(node: ASTNode, astModel: GroovyAstModel): ClassNode? {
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
    return found
}

private fun outerClassScopes(start: ClassNode): Sequence<ClassNode> = sequence {
    val visited = Collections.newSetFromMap(IdentityHashMap<ClassNode, Boolean>())
    var current: ClassNode? = start
    while (current != null && visited.add(current)) {
        yield(current)
        current = current.outerClass
    }
}

private fun MethodCallExpression.selectorStart(): Pair<Int, Int> = method.lineNumber - 1 to method.columnNumber - 1

// An initializer's inferred type can become stale after reassignment.
private fun MethodCallExpression.hasStableReceiver(): Boolean = when (val receiver = objectExpression) {
    is ClassExpression -> true
    is ConstructorCallExpression -> !receiver.isUsingAnonymousInnerClass
    is CastExpression -> true
    is VariableExpression -> {
        val self = isImplicitThis || receiver.isThisExpression || receiver.isSuperExpression
        self || receiver.hasDeclaredReceiverType()
    }
    else -> false
}

// The semantic index can infer an initializer type for Object as well as def and type placeholders.
private fun VariableExpression.hasDeclaredReceiverType(): Boolean {
    val binding = accessedVariable ?: return false
    val declared = binding.originType ?: return false
    return !binding.isDynamicTyped && !declared.isGenericsPlaceHolder && !TypeStringUtils.isDynamicType(declared.name)
}
