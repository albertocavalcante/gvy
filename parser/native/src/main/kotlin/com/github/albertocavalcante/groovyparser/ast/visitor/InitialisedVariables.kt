// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast.visitor

import org.codehaus.groovy.ast.ClassCodeVisitorSupport
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.Variable
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.CastExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MapEntryExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PostfixExpression
import org.codehaus.groovy.ast.expr.PrefixExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.syntax.Types
import java.util.Collections
import java.util.IdentityHashMap

/**
 * The type of each untyped variable that is initialised by a constructor call, a cast or a map literal and that
 * nothing in the document assigns again. A field may also be set by name (`x.field = 1`, `x.setField(1)`,
 * `new X(field: 1)`), so any such name counts, and every field does when the name is computed (`this[key] = 1`).
 * An assignment to an untyped field from another file is not seen.
 */
internal class InitialisedVariables : ClassCodeVisitorSupport() {
    private val initialised = IdentityHashMap<Variable, ClassNode>()
    private val assigned: MutableSet<Variable> = Collections.newSetFromMap(IdentityHashMap())
    private val assignedNames = mutableSetOf<String>()
    private var assignsComputedName = false

    fun typeOf(variable: Variable): ClassNode? {
        val declared = variable.declared()
        val isAssigned =
            declared in assigned || (declared is FieldNode && (assignsComputedName || declared.name in assignedNames))
        return initialised[declared].takeUnless { isAssigned }
    }

    override fun getSourceUnit(): SourceUnit? = null

    override fun visitField(node: FieldNode) {
        initialise(node, node.initialExpression)
        super.visitField(node)
    }

    override fun visitDeclarationExpression(expression: DeclarationExpression) {
        if (!expression.isMultipleAssignmentDeclaration) {
            initialise(expression.variableExpression, expression.rightExpression)
        }
        super.visitDeclarationExpression(expression)
    }

    override fun visitBinaryExpression(expression: BinaryExpression) {
        if (expression !is DeclarationExpression && expression.isAssignment()) assign(expression.leftExpression)
        super.visitBinaryExpression(expression)
    }

    override fun visitPrefixExpression(expression: PrefixExpression) {
        assign(expression.expression)
        super.visitPrefixExpression(expression)
    }

    override fun visitPostfixExpression(expression: PostfixExpression) {
        assign(expression.expression)
        super.visitPostfixExpression(expression)
    }

    override fun visitMapEntryExpression(expression: MapEntryExpression) {
        ((expression.keyExpression as? ConstantExpression)?.value as? String)?.let(assignedNames::add)
        super.visitMapEntryExpression(expression)
    }

    override fun visitMethodCallExpression(call: MethodCallExpression) {
        val method = call.methodAsString.orEmpty()
        if (method.startsWith("set")) {
            val property = method.removePrefix("set")
            assignedNames += listOf(property, property.replaceFirstChar { it.lowercaseChar() })
        }
        if (method in setOf("setProperty", "putAt")) {
            (call.arguments as? TupleExpression)?.expressions?.firstOrNull()?.let(::assignName)
        }
        super.visitMethodCallExpression(call)
    }

    private fun initialise(variable: Variable, value: Expression?) {
        val statesType = value is ConstructorCallExpression || value is MapExpression || value is CastExpression
        if (statesType) initialised[variable] = value.type
    }

    private fun assign(target: Expression) {
        when (target) {
            is VariableExpression -> {
                target.accessedVariable?.let { assigned += it.declared() }
                // In a closure the name may be a property of the delegate.
                assignedNames += target.name
            }
            is PropertyExpression -> assignName(target.property)
            is BinaryExpression -> if (!target.leftExpression.isMapOrList()) assignName(target.rightExpression)
            is TupleExpression -> target.expressions.forEach(::assign)
        }
    }

    /** An assignment to an element of a map, list or array sets no property. */
    private fun Expression.isMapOrList(): Boolean {
        val type = ((this as? VariableExpression)?.accessedVariable ?: return false).declaredType()
        return type != null && (type.isMap() || type.isContainer()) && !type.isPrimaryClassNode
    }

    private fun assignName(name: Expression) {
        if (name is ConstantExpression) assignedNames += name.value.toString() else assignsComputedName = true
    }

    private fun Variable.declared(): Variable = (this as? PropertyNode)?.field ?: this
}

internal fun BinaryExpression.isAssignment(): Boolean = Types.ofType(operation.type, Types.ASSIGNMENT_OPERATOR)
