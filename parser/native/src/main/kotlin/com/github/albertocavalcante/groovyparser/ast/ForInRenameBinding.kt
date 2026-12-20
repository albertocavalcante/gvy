// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.ForStatement
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Prove a destination name is safe for a for-in binding. Groovy rejects a declaration that shares a name
 * with an enclosing local. A name already used within the loop may also be captured by the renamed variable.
 * Other kinds of declarations retain their existing rename checks.
 */
fun ASTNode.hasSafeForInDestinationName(name: String, visitor: GroovyAstModel): Boolean {
    val loop = visitor.getParent(this) as? ForStatement ?: return true
    if (loop.variable !== this) return true
    val scope = loop.variableScope ?: return false
    val enclosingConflict = generateSequence(scope) { it.parent }.any { it.getDeclaredVariable(name) != null }
    return !enclosingConflict && !loop.hasNameUse(name, visitor)
}

private fun ForStatement.hasNameUse(name: String, visitor: GroovyAstModel): Boolean {
    val seen = Collections.newSetFromMap(IdentityHashMap<ASTNode, Boolean>())
    val pending = ArrayDeque(visitor.getChildren(this))
    while (pending.isNotEmpty()) {
        val node = pending.removeFirst()
        if (!seen.add(node)) continue
        if (node.mayBindToLoopVariable(name)) return true
        pending.addAll(visitor.getChildren(node))
    }
    return false
}

private fun ASTNode.mayBindToLoopVariable(name: String): Boolean = when (this) {
    is Parameter -> this.name == name
    is VariableExpression -> this.name == name
    // Groovy represents an implicit closure parameter with an empty array; an explicit -> is null.
    is ClosureExpression -> name == "it" && parameters?.isEmpty() == true
    // A local variable may also turn a previously implicit method call into a closure call.
    is MethodCallExpression -> isImplicitThis && methodAsString == name
    is StaticMethodCallExpression -> method == name
    else -> false
}
