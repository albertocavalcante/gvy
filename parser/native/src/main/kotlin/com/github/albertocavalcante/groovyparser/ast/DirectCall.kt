// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.codehaus.groovy.ast.stmt.Statement

/** Facts about a direct, implicit- or explicit-this call. No compiler nodes are exposed by this result. */
data class DirectCall(val name: String, val closureOnly: Boolean)

/**
 * Enclosing closure calls, outermost first, when every closure is a direct argument of a whole
 * call statement in its enclosing closure or the script body. An opaque or non-direct boundary
 * yields null, rather than allowing an outer same-named call to establish ownership.
 */
fun GroovyAstModel.directBlockCallPath(node: ASTNode?, module: ModuleNode?): List<DirectCall>? =
    node?.let { directClosureCalls(containingClosures(it), module) }

/** The same path with the final direct call statement appended (for call-name hover). */
fun GroovyAstModel.directStatementCallPath(call: MethodCallExpression, module: ModuleNode?): List<DirectCall>? {
    val closures = containingClosures(call)
    val enclosing = directClosureCalls(closures, module) ?: return null
    val body = closures.lastOrNull()?.code ?: module?.statementBlock
    if (!call.isDirectStatementIn(body)) return null
    return call.directCall()?.let { enclosing + it }
}

private fun GroovyAstModel.containingClosures(node: ASTNode): List<ClosureExpression> =
    generateSequence(node) { getParent(it) }.filterIsInstance<ClosureExpression>().toList().asReversed()

private fun GroovyAstModel.directClosureCalls(
    closures: List<ClosureExpression>,
    module: ModuleNode?,
): List<DirectCall>? {
    val path = mutableListOf<DirectCall>()
    var body: Statement? = module?.statementBlock
    for (closure in closures) {
        val owner = closureOwner(closure)
        if (owner == null || !owner.isDirectStatementIn(body)) return null
        path.add(owner.directCall() ?: return null)
        body = closure.code
    }
    return path
}

private fun GroovyAstModel.closureOwner(closure: ClosureExpression): MethodCallExpression? {
    val owner = generateSequence(getParent(closure)) { getParent(it) }
        .takeWhile { it !is ClosureExpression && it !is Statement }
        .filterIsInstance<MethodCallExpression>()
        .firstOrNull() ?: return null
    val arguments = owner.arguments
    val isDirectArgument = arguments === closure ||
        (arguments is TupleExpression && arguments.expressions.any { it === closure })
    return owner.takeIf { isDirectArgument }
}

private fun MethodCallExpression.isDirectStatementIn(body: Statement?): Boolean = when (body) {
    // The parent index can omit synthetic script blocks; inspect the actual body statements.
    is BlockStatement -> body.statements.any { it is ExpressionStatement && it.expression === this }
    is ExpressionStatement -> body.expression === this
    else -> false
}

private fun MethodCallExpression.directCall(): DirectCall? {
    val receiver = objectExpression as? VariableExpression
    val hasThisReceiver = isImplicitThis || receiver?.isThisExpression == true
    if (isSafe || isSpreadSafe || !hasThisReceiver) return null
    val name = methodAsString ?: return null
    val closureOnly = arguments is ClosureExpression ||
        (arguments as? TupleExpression)?.expressions?.singleOrNull() is ClosureExpression
    return DirectCall(name, closureOnly)
}
