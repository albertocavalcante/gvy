// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.isDynamic
import com.github.albertocavalcante.gvy.semantics.SemanticType
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.Variable
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.codehaus.groovy.syntax.Types

/** Assignment evidence belongs to the same parse as the call. Build it at most once per request. */
internal class LocalAssignments(private val astModel: GroovyAstModel) {
    /** Once a write could have occurred, only a concrete declared type is reliable. */
    fun typeAfterWrite(variable: VariableExpression, call: MethodCallExpression): SemanticType? = when {
        !mayBeReassigned(variable, call) -> null
        variable.isDynamicTyped || variable.originType.name == "java.lang.Object" ->
            SemanticType.Unknown("Reassigned local")
        else -> SemanticType.Known(variable.originType.name)
    }

    /**
     * Local variables assigned anywhere after their declaration, including inside closures that capture
     * them, built once per request on first use. Their declared initializer no longer tells the type.
     */
    private val assignments: Map<Variable, List<BinaryExpression>> by lazy {
        astModel.getAllNodes().asSequence()
            .filterIsInstance<BinaryExpression>()
            .filter { it !is DeclarationExpression && Types.isAssignment(it.operation.type) }
            .flatMap { assignment ->
                // `(u, v) = [...]` assigns every variable of the tuple on the left.
                val targets = when (val left = assignment.leftExpression) {
                    is TupleExpression -> left.expressions.asSequence()
                    else -> sequenceOf(left)
                }
                targets.mapNotNull { (it as? VariableExpression)?.accessedVariable }
                    .map { variable -> variable to assignment }
            }
            .groupBy({ it.first }, { it.second })
    }

    /** Only trust source order for direct statements in the same method body, never across a closure or loop. */
    private fun mayBeReassigned(variable: Variable, call: MethodCallExpression): Boolean {
        val writes = assignments[variable] ?: return false
        val statement = astModel.getParent(call) as? ExpressionStatement
        val block = statement?.let { astModel.getParent(it) } as? BlockStatement
        if (block == null || astModel.getParent(block) !is MethodNode) return true
        return writes.any { write ->
            val parent = astModel.getParent(write) as? ExpressionStatement
            parent == null || astModel.getParent(parent) !== block || !write.isAfter(call)
        }
    }

    private fun BinaryExpression.isAfter(call: MethodCallExpression): Boolean = call.lastLineNumber > 0 && (
        lineNumber > call.lastLineNumber ||
            (lineNumber == call.lastLineNumber && call.lastColumnNumber > 0 && columnNumber >= call.lastColumnNumber)
        )
}

/** Hover and signature help must agree on when a declaration still describes the receiver. */
internal fun inferCallReceiver(
    target: Expression,
    call: MethodCallExpression,
    model: GroovyAstModel?,
    infer: (Expression) -> SemanticType,
): SemanticType {
    val binding = (target as? VariableExpression)?.accessedVariable
    val local = binding as? VariableExpression
    val afterWrite = if (local != null && model != null) LocalAssignments(model).typeAfterWrite(local, call) else null
    val explicitObject = binding != null && !binding.isDynamicTyped && binding.originType.name == "java.lang.Object"
    return when {
        afterWrite != null && explicitObject -> SemanticType.Known("java.lang.Object")
        afterWrite != null -> afterWrite
        !target.type.isDynamic() -> SemanticType.Known(target.type.name)
        explicitObject -> {
            val declaration = local?.let { model?.getParent(it) as? DeclarationExpression }
            val initializer = declaration?.takeIf { it.leftExpression === local }?.rightExpression
            when (val type = initializer?.let(infer)) {
                is SemanticType.Known, is SemanticType.Primitive, is SemanticType.Array -> type
                is SemanticType.Dynamic, is SemanticType.Unknown, is SemanticType.Null, is SemanticType.Union, null ->
                    SemanticType.Known("java.lang.Object")
            }
        }
        else -> infer(target)
    }
}
