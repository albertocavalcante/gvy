// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.rename

import com.github.albertocavalcante.groovyparser.api.internal.ast.InterfaceWalk
import com.github.albertocavalcante.groovyparser.api.internal.ast.allInterfacesChecked
import com.github.albertocavalcante.groovyparser.api.internal.ast.hasCyclicSuperClassChain
import com.github.albertocavalcante.groovyparser.api.internal.ast.isDerivedFromSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.isScriptSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.superClassChain
import com.github.albertocavalcante.groovyparser.ast.resolveToDefinition
import com.github.albertocavalcante.groovyparser.ast.types.Position
import com.github.albertocavalcante.gvy.semantics.TypeStringUtils
import com.github.albertocavalcante.gvy.semantics.db.OccurrenceRole
import com.github.albertocavalcante.gvy.semantics.db.SemanticDocumentBuilder
import com.github.albertocavalcante.nativeapi.ParseResult
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.expr.CastExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import java.net.URI

/** Groovy may put the synthetic receiver, the selector or the call itself under the cursor. */
internal fun ParseResult.renameNodeAt(target: ASTNode, uri: URI, cursor: Position): ASTNode? {
    val call = implicitCall(target) ?: return target
    val selector = call.method
    val onSelector = cursor.line + 1 == selector.lineNumber &&
        cursor.character + 1 in selector.columnNumber until selector.lastColumnNumber
    val name = call.methodAsString ?: return null
    return symbolTable.registry.findMethodDeclarations(uri, name).singleOrNull()?.takeIf { onSelector }
}

private fun ParseResult.implicitCall(target: ASTNode): MethodCallExpression? {
    val call = when (target) {
        is MethodCallExpression -> target
        else -> (astModel.getParent(target) as? MethodCallExpression)
            ?.takeIf { it.method === target || it.objectExpression === target }
    }
    return call?.takeIf { it.isImplicitThis }
}

/** Require the same evidence from the declaration as from a call. */
internal fun RenameProvider.RenameTarget.hasSafeMethodBinding(): Boolean {
    val method = definition as? MethodNode ?: return true
    val parsed = compiled.parseResult
    val call = parsed.implicitCall(node)
    if (method.isConstructor || (call == null && !parsed.hasImplicitClassCall(documentUri, method))) return true
    val unique = parsed.symbolTable.registry.findMethodDeclarations(documentUri, method.name).singleOrNull()
    return unique === method && method.hasIndependentName() &&
        parsed.provesCallGroup(documentUri, method, call)
}

// A script's top-level methods and calls through aliases have different ownership rules.
// Keep their existing declaration paths when there is no implicit class call to validate.
private fun ParseResult.hasImplicitClassCall(uri: URI, method: MethodNode): Boolean =
    !method.declaringClass.isScriptSafe() && astModel.getNodes(uri).any {
        it is MethodCallExpression && it.isImplicitThis && it.methodAsString == method.name
    }

// A binary superclass or interface may require the spelling even when the file declares it only once.
private fun MethodNode.hasIndependentName(): Boolean {
    if (declaringClass.hasCyclicSuperClassChain()) return false
    val parents = declaringClass.superClassChain().toList()
    if (parents.any { it.getDeclaredMethods(name).isNotEmpty() }) return false
    // A subclass may satisfy a new interface with the inherited implementation.
    val implementors = declaringClass.module.classes.filter { it.isDerivedFromSafe(declaringClass) }
    return (parents + implementors).all { owner ->
        val walk = owner.allInterfacesChecked()
        walk is InterfaceWalk.Complete && walk.interfaces.none { it.getDeclaredMethods(name).isNotEmpty() }
    }
}

private fun ParseResult.provesCallGroup(uri: URI, method: MethodNode, call: MethodCallExpression?): Boolean {
    // An index lookup by URI could mix compilations. Use the held AST for scope and dispatch evidence.
    val builder = SemanticDocumentBuilder(ast ?: return false, uri)
    val document = builder.build()
    if (builder.hasUnresolvedIndirectUse(method.name)) return false
    val id = SemanticDocumentBuilder.createMethodSymbolId(method.declaringClass, method).id
    val selectors = document.findOccurrences(id).filter { it.role == OccurrenceRole.CALL }
        .map { it.range.startLine to it.range.startColumn }.toSet()
    return (call == null || call.selectorStart() in selectors) && checksEveryCall(uri, method, selectors)
}

private fun ParseResult.checksEveryCall(uri: URI, method: MethodNode, selectors: Set<Pair<Int, Int>>): Boolean {
    // Every call the reference collector could edit needs the same proof, including calls in closures.
    // A known unrelated receiver is already excluded by resolveToDefinition.
    return astModel.getNodes(uri).asSequence().filterIsInstance<MethodCallExpression>().all {
        when {
            it.method.text != method.name -> true
            it.selectorStart() in selectors -> it.hasStableReceiver()
            else -> it.resolveToDefinition(astModel, symbolTable, strict = false) !== method
        }
    }
}

private fun MethodCallExpression.selectorStart(): Pair<Int, Int> = method.lineNumber - 1 to method.columnNumber - 1

// An initializer's inferred type can become stale after reassignment.
private fun MethodCallExpression.hasStableReceiver(): Boolean = when (val receiver = objectExpression) {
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
