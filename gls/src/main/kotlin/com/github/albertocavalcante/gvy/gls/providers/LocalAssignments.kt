// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.isDynamic
import com.github.albertocavalcante.gvy.semantics.SemanticType
import org.codehaus.groovy.ast.DynamicVariable
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.Variable
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.codehaus.groovy.syntax.Types
import java.util.Collections
import java.util.IdentityHashMap

/** Assignment evidence belongs to the same parse as the call. Build it at most once per request. */
internal class LocalAssignments(private val astModel: GroovyAstModel) {
    /** Once a write could have occurred, only a concrete declared type is reliable. */
    fun typeAfterWrite(variable: VariableExpression, call: Expression): SemanticType? = when {
        !mayBeReassigned(variable, call) -> null
        variable.isDynamicTyped || variable.originType.name == "java.lang.Object" ->
            SemanticType.Unknown("Reassigned local")
        else -> SemanticType.Known(variable.originType.name)
    }

    /**
     * Local variables assigned anywhere after their declaration, including inside closures that capture
     * them, built once per request on first use. Their declared initializer no longer tells the type.
     */
    private val writes by lazy {
        astModel.getAllNodes().asSequence()
            .filterIsInstance<BinaryExpression>()
            .filter { it !is DeclarationExpression && Types.isAssignment(it.operation.type) }
            .flatMap { assignment ->
                // `(u, v) = [...]` assigns every variable of the tuple on the left.
                val targets = when (val left = assignment.leftExpression) {
                    is TupleExpression -> left.expressions.asSequence()
                    else -> sequenceOf(left)
                }
                targets.map { it to assignment }
            }.toList()
    }

    private val assignments by lazy {
        writes.mapNotNull { (target, assignment) ->
            (target as? VariableExpression)?.accessedVariable?.let { it to assignment }
        }.groupBy({ it.first }, { it.second })
    }

    /** Script binding reads and writes need not share a DynamicVariable instance. */
    private val dynamicWrites by lazy {
        writes.mapNotNullTo(mutableSetOf()) { (target, _) ->
            when (target) {
                is VariableExpression -> (target.accessedVariable as? DynamicVariable)?.name
                is PropertyExpression -> target.propertyAsString?.takeIf {
                    (target.objectExpression as? VariableExpression)?.isThisExpression == true
                }
                else -> null
            }
        }
    }

    fun hasDynamicWrite(name: String): Boolean = name in dynamicWrites

    /** Only trust source order for direct statements in the same method body, never across a closure or loop. */
    private fun mayBeReassigned(variable: Variable, call: Expression): Boolean {
        val writes = assignments[variable] ?: return false
        val seen = Collections.newSetFromMap(IdentityHashMap<Expression, Boolean>())
        var parent = astModel.getParent(call)
        while (parent is Expression && parent !is ClosureExpression && seen.add(parent)) {
            parent = astModel.getParent(parent)
        }
        val statement = parent as? ExpressionStatement
        val block = statement?.let { astModel.getParent(it) } as? BlockStatement
        if (block == null || astModel.getParent(block) !is MethodNode) return true
        return writes.any { write ->
            val writeStatement = astModel.getParent(write) as? ExpressionStatement
            writeStatement == null || astModel.getParent(writeStatement) !== block || !write.isAfter(call)
        }
    }

    private fun BinaryExpression.isAfter(call: Expression): Boolean = call.lastLineNumber > 0 && (
        lineNumber > call.lastLineNumber ||
            (lineNumber == call.lastLineNumber && call.lastColumnNumber > 0 && columnNumber >= call.lastColumnNumber)
        )
}

/** Completion, hover and signature help must agree on when a declaration still describes the receiver. */
internal fun inferCallReceiver(
    target: Expression,
    call: Expression,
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
