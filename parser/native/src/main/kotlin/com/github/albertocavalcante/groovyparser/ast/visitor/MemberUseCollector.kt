// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast.visitor

import com.github.albertocavalcante.groovyparser.ast.isDynamicOrObject
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.AnnotatedNode
import org.codehaus.groovy.ast.ClassCodeVisitorSupport
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.DynamicVariable
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.Variable
import org.codehaus.groovy.ast.expr.AttributeExpression
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.CastExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.NamedArgumentListExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.CatchStatement
import org.codehaus.groovy.ast.stmt.ForStatement
import org.codehaus.groovy.control.SourceUnit

/**
 * Records what every use of the name of [member] in a class refers to. A place this walk does not know is not
 * recorded, which the coverage check then reports as a use it cannot classify; so nothing here needs to be complete.
 */
internal class MemberUseCollector(private val member: FieldNode, initialisedType: (Variable) -> ClassNode?) :
    ClassCodeVisitorSupport() {
    private val name = member.name
    private val receivers = MemberReceivers(member, initialisedType)
    private var scope = MemberScope(member.owner, isStatic = false)

    /** Whether a map literal here may be turned into the member's class, whose properties its keys then name. */
    private var mapsConstruct = false

    val sites = mutableListOf<MemberNameSite>()

    override fun getSourceUnit(): SourceUnit? = null

    override fun visitClass(node: ClassNode) {
        within(MemberScope(node, isStatic = false)) { super.visitClass(node) }
    }

    override fun visitConstructorOrMethod(node: MethodNode, isConstructor: Boolean) {
        if (node.name == name) sites += MemberNameSite.OfMethod(node)
        within(MemberScope(node.declaringClass ?: scope.type, node.isStatic)) {
            node.parameters.orEmpty().forEach(::parameter)
            converting(receivers.mayConstruct(node.returnType)) { super.visitConstructorOrMethod(node, isConstructor) }
        }
    }

    override fun visitField(node: FieldNode) {
        if (node.name == name && node !== member) sites += MemberNameSite.OfField(node)
        within(scope.copy(isStatic = node.isStatic)) {
            converting(receivers.mayConstruct(node.originType)) { super.visitField(node) }
        }
    }

    override fun visitAnnotations(node: AnnotatedNode) {
        node.annotations.forEach { annotation ->
            annotation.members[name]?.let { sites += MemberNameSite.OfAnnotationMember(annotation, it) }
        }
        super.visitAnnotations(node)
    }

    override fun visitVariableExpression(expression: VariableExpression) {
        if (expression.name == name) record(expression, variableUse(expression.accessedVariable))
        super.visitVariableExpression(expression)
    }

    override fun visitDeclarationExpression(expression: DeclarationExpression) {
        val isTyped = !expression.isMultipleAssignmentDeclaration &&
            receivers.mayConstruct(expression.variableExpression.originType)
        converting(isTyped) { super.visitDeclarationExpression(expression) }
    }

    override fun visitBinaryExpression(expression: BinaryExpression) {
        val isConverted = expression.isAssignment() &&
            expression !is DeclarationExpression &&
            receivers.mayConstruct(expression.leftExpression, scope)
        converting(mapsConstruct || isConverted) { super.visitBinaryExpression(expression) }
    }

    override fun visitCastExpression(expression: CastExpression) {
        converting(mapsConstruct || receivers.mayConstruct(expression.type)) {
            super.visitCastExpression(expression)
        }
    }

    override fun visitPropertyExpression(expression: PropertyExpression) {
        property(expression)
        super.visitPropertyExpression(expression)
    }

    override fun visitAttributeExpression(expression: AttributeExpression) {
        property(expression)
        super.visitAttributeExpression(expression)
    }

    override fun visitMethodCallExpression(call: MethodCallExpression) {
        if (call.methodAsString == name) record(call.method, callUse(call))
        call.objectExpression.visit(this)
        call.method.visit(this)
        arguments(call.arguments, construct = call.methodAsString in CONSTRUCTING_METHODS)
    }

    override fun visitStaticMethodCallExpression(call: StaticMethodCallExpression) {
        if (call.method == name) sites += MemberNameSite.OfStaticCall(call)
        arguments(call.arguments, construct = false)
    }

    override fun visitConstructorCallExpression(call: ConstructorCallExpression) {
        val constructed = if (call.isSpecialCall) scope.type else call.type
        arguments(call.arguments, receivers.mayConstruct(constructed))
    }

    override fun visitMapExpression(expression: MapExpression) {
        expression.mapEntryExpressions
            .map { it.keyExpression }
            .filter { it is ConstantExpression && it.value == name }
            .forEach { record(it, if (mapsConstruct) MemberUse.UNPROVEN else MemberUse.OTHER) }
        super.visitMapExpression(expression)
    }

    override fun visitClosureExpression(expression: ClosureExpression) {
        expression.parameters.orEmpty().forEach(::parameter)
        super.visitClosureExpression(expression)
    }

    override fun visitCatchStatement(statement: CatchStatement) {
        statement.variable?.let(::parameter)
        super.visitCatchStatement(statement)
    }

    override fun visitForLoop(loop: ForStatement) {
        loop.variable?.takeUnless { it === ForStatement.FOR_LOOP_DUMMY }?.let(::parameter)
        super.visitForLoop(loop)
    }

    private fun parameter(parameter: Parameter) {
        if (parameter.name == name) sites += MemberNameSite.OfParameter(parameter)
        visitAnnotations(parameter)
        converting(receivers.mayConstruct(parameter.originType)) { parameter.initialExpression?.visit(this) }
    }

    private fun property(expression: PropertyExpression) {
        if (expression.propertyAsString != name) return
        val use = if (expression.isSpreadSafe) {
            MemberUse.UNPROVEN
        } else {
            receivers.use(expression.objectExpression, scope)
        }
        record(expression.property, use)
    }

    /** A map literal given to a constructor sets properties; one given to a method is only a map. */
    private fun arguments(arguments: Expression, construct: Boolean) {
        val values = (arguments as? TupleExpression)?.expressions ?: listOf(arguments)
        values.forEach { value ->
            converting(construct && (value is MapExpression || value is NamedArgumentListExpression)) {
                value.visit(this)
            }
        }
    }

    private fun variableUse(variable: Variable?): MemberUse = when (variable) {
        null, is DynamicVariable -> MemberUse.UNPROVEN
        member -> MemberUse.MEMBER
        is PropertyNode -> if (variable.field === member) MemberUse.MEMBER else MemberUse.OTHER
        else -> MemberUse.OTHER
    }

    /** `c.action()` runs the closure in the property `action` when no method has that name. */
    private fun callUse(call: MethodCallExpression): MemberUse {
        val owner = member.owner
        val hasBuilder = owner.annotations.any { it.classNode.nameWithoutPackage == "Builder" }
        val holdsCallable = member.originType.isDynamicOrObject() ||
            member.originType.isGenericsPlaceHolder ||
            member.originType.isOrExtends(ClassHelper.CLOSURE_TYPE) ||
            member.originType.getMethods("call").isNotEmpty()
        return when {
            !hasBuilder && (!holdsCallable || owner.getMethods(name).isNotEmpty()) -> MemberUse.OTHER
            receivers.use(call.objectExpression, scope) == MemberUse.OTHER -> MemberUse.OTHER
            else -> MemberUse.UNPROVEN
        }
    }

    private fun record(node: ASTNode, use: MemberUse) {
        sites += MemberNameSite.Reference(node, use)
    }

    private inline fun within(inner: MemberScope, visit: () -> Unit) {
        val outer = scope
        scope = inner
        visit()
        scope = outer
    }

    private inline fun converting(construct: Boolean, visit: () -> Unit) {
        val outer = mapsConstruct
        mapsConstruct = construct
        visit()
        mapsConstruct = outer
    }

    private companion object {
        /** Methods whose named arguments set properties of the object they return. */
        val CONSTRUCTING_METHODS = setOf("newInstance", "copyWith")
    }
}
