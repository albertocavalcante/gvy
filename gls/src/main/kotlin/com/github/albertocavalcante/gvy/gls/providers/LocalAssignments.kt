// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.isDynamic
import com.github.albertocavalcante.gvy.semantics.SemanticType
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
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
import org.codehaus.groovy.ast.stmt.ForStatement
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

    /** All assignment targets (including declarations), indexed once per request on first use. */
    private val allAssignmentTargets: List<Pair<Expression, BinaryExpression>> by lazy {
        val result = mutableListOf<Pair<Expression, BinaryExpression>>()
        astModel.getAllNodes().forEach { node ->
            if (node is BinaryExpression && Types.isAssignment(node.operation.type)) {
                // `(u, v) = [...]` assigns every variable of the tuple on the left.
                when (val left = node.leftExpression) {
                    is TupleExpression -> left.expressions.forEach { target -> result.add(target to node) }
                    else -> result.add(left to node)
                }
            }
        }
        result
    }

    /**
     * Local variables assigned anywhere after their declaration, including inside closures that capture
     * them, built once per request on first use. Their declared initializer no longer tells the type.
     */
    private val writes by lazy {
        allAssignmentTargets.filter { (_, assignment) -> assignment !is DeclarationExpression }
    }

    /** Single-pass name index over all assignment/declaration targets for O(matches) [hasValueBinding] queries. */
    private val targetsByName: Map<String, List<Pair<Expression, BinaryExpression>>> by lazy {
        val grouped = HashMap<String, MutableList<Pair<Expression, BinaryExpression>>>()
        allAssignmentTargets.forEach { pair ->
            val target = pair.first
            val binding = target.bindingName()
            val varName = (target as? VariableExpression)?.name
            if (binding != null) {
                grouped.getOrPut(binding) { mutableListOf() }.add(pair)
            }
            if (varName != null && varName != binding) {
                grouped.getOrPut(varName) { mutableListOf() }.add(pair)
            }
        }
        grouped
    }

    private val assignments by lazy {
        writes.mapNotNull { (target, assignment) ->
            (target as? VariableExpression)?.accessedVariable?.let { it to assignment }
        }.groupBy({ it.first }, { it.second })
    }

    /** Script binding reads and writes need not share a DynamicVariable instance. */
    private val dynamicWrites by lazy {
        writes.mapNotNullTo(mutableSetOf()) { (target, _) -> target.bindingName() }
    }

    private fun Expression.bindingName(): String? = when (this) {
        is VariableExpression -> (accessedVariable as? DynamicVariable)?.name
        is PropertyExpression -> propertyAsString?.takeIf {
            (objectExpression as? VariableExpression)?.isThisExpression == true
        }
        else -> null
    }

    fun hasDynamicWrite(name: String): Boolean = name in dynamicWrites

    /**
     * An unlinked read in a partial parse can still have a visible declaration or script assignment. A binding
     * only counts inside the class that owns it, and a declaration only for reads after it within its scope.
     */
    fun hasValueBinding(read: VariableExpression): Boolean {
        val candidates = targetsByName[read.name] ?: return false
        val scopes = scopesOf(read).toList()
        val readOwner = owningClass(read)
        return candidates.any { (target, assignment) ->
            when {
                target.bindingName() == read.name -> owningClass(assignment) === readOwner
                target !is VariableExpression || target.name != read.name -> false
                assignment is DeclarationExpression -> {
                    val owner = scopesOf(assignment).firstOrNull()
                    scopes.any { it === owner } && assignment.endsBefore(read)
                }
                else -> target.accessedVariable == null && owningClass(assignment) === readOwner
            }
        }
    }

    /** The declared class around [node]; script top level and script methods share one owner, `null`. */
    private fun owningClass(node: ASTNode): ClassNode? = scopesOf(node).firstNotNullOfOrNull {
        when (it) {
            is ClassNode -> it
            is MethodNode -> it.declaringClass
            else -> null
        }
    }?.takeUnless { it.isScript }

    /** A declaration does not bind its own initializer or anything before it. Unknown positions stay conservative. */
    private fun DeclarationExpression.endsBefore(read: VariableExpression): Boolean {
        if (lastLineNumber <= 0 || read.lineNumber <= 0) return true
        return read.lineNumber > lastLineNumber ||
            (read.lineNumber == lastLineNumber && read.columnNumber >= lastColumnNumber)
    }

    private fun scopesOf(node: ASTNode): Sequence<ASTNode> {
        val seen = Collections.newSetFromMap(IdentityHashMap<ASTNode, Boolean>())
        return generateSequence(astModel.getParent(node), astModel::getParent).takeWhile(seen::add)
            .filter {
                it is BlockStatement || it is ForStatement || it is ClosureExpression ||
                    it is MethodNode || it is ClassNode
            }
    }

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
    assignments: LocalAssignments? = null,
    infer: (Expression) -> SemanticType,
): SemanticType {
    val binding = (target as? VariableExpression)?.accessedVariable
    val local = binding as? VariableExpression
    val afterWrite = if (local != null) {
        (assignments ?: model?.let(::LocalAssignments))?.typeAfterWrite(local, call)
    } else {
        null
    }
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
