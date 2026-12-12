// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.rename

import com.github.albertocavalcante.groovyparser.api.internal.ast.InterfaceWalk
import com.github.albertocavalcante.groovyparser.api.internal.ast.allInterfacesChecked
import com.github.albertocavalcante.groovyparser.api.internal.ast.hasCyclicSuperClassChain
import com.github.albertocavalcante.groovyparser.api.internal.ast.isDerivedFromSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.superClassChain
import com.github.albertocavalcante.groovyparser.ast.resolveToDefinition
import com.github.albertocavalcante.groovyparser.ast.types.Position
import com.github.albertocavalcante.gvy.semantics.db.OccurrenceRole
import com.github.albertocavalcante.gvy.semantics.db.SemanticDocumentBuilder
import com.github.albertocavalcante.nativeapi.ParseResult
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import java.net.URI

/** Groovy may put the synthetic receiver, the selector or the call itself under the cursor. */
internal fun ParseResult.renameNodeAt(target: ASTNode, uri: URI, cursor: Position): ASTNode? {
    val call = when (target) {
        is MethodCallExpression -> target
        else -> (astModel.getParent(target) as? MethodCallExpression)
            ?.takeIf { it.method === target || it.objectExpression === target }
    }
    if (call == null || !call.isImplicitThis) return target

    // The reference collector can choose the first same-named declaration, even for an override.
    val name = call.methodAsString ?: return null
    return symbolTable.registry.findMethodDeclarations(uri, name).singleOrNull()
        ?.takeIf { it.hasIndependentName() && provesCallGroup(uri, it, call, cursor) }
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

private fun ParseResult.provesCallGroup(
    uri: URI,
    method: MethodNode,
    call: MethodCallExpression,
    cursor: Position,
): Boolean {
    // An index lookup by URI could mix compilations. Use the held AST for scope and dispatch evidence.
    val builder = SemanticDocumentBuilder(ast ?: return false, uri)
    val document = builder.build()
    if (builder.hasUnresolvedIndirectUse(method.name)) return false
    val id = SemanticDocumentBuilder.createMethodSymbolId(method.declaringClass, method).id
    val selectors = document.findOccurrences(id).filter { it.role == OccurrenceRole.CALL }
        .associate { (it.range.startLine to it.range.startColumn) to it.range }
    val selector = selectors[call.selectorStart()] ?: return false
    return selector.contains(cursor.line, cursor.character) && checksEveryCall(uri, method, selectors.keys)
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
private fun MethodCallExpression.hasStableReceiver(): Boolean {
    val receiver = objectExpression as? VariableExpression ?: return false
    return isImplicitThis || receiver.isThisExpression || receiver.accessedVariable?.isDynamicTyped == false
}
