// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast.visitor

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.AnnotatedNode
import org.codehaus.groovy.ast.ClassCodeVisitorSupport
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
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.MethodPointerExpression
import org.codehaus.groovy.ast.expr.PostfixExpression
import org.codehaus.groovy.ast.expr.PrefixExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.SpreadExpression
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.CatchStatement
import org.codehaus.groovy.ast.stmt.ForStatement
import org.codehaus.groovy.classgen.ReturnAdder
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.syntax.Types
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Records what every use of the name of [member] in the classes of a module refers to. A place this walk does not know
 * is not recorded, which the rename then reports as a use it cannot classify. A place recorded as [MemberUse.OTHER]
 * is left behind by the rename, so that verdict needs proof; without it the use is [MemberUse.UNPROVEN].
 */
internal class MemberUseCollector(
    private val member: FieldNode,
    private val classes: List<ClassNode>,
    initialisedType: (Variable) -> ClassNode?,
) : ClassCodeVisitorSupport() {
    private val name = member.name
    private val receivers = MemberReceivers(member, classes, initialisedType)
    private val conversions = MapConversions(receivers)
    private val delegates = ClosureDelegates(classes)
    private val calls = MemberCalls(member, classes, receivers)
    private val written: MutableSet<Expression> = Collections.newSetFromMap(IdentityHashMap())
    private var scope = MemberScope(member.owner)

    /** What a map literal at this place becomes. */
    private var target: MapTarget = MapTarget.Unchanged

    private val recorded = mutableListOf<MemberNameSite>()
    private val plainMapKeys = mutableListOf<ASTNode>()

    fun collect(): List<MemberNameSite> {
        classes.forEach(::visitClass)
        // An enum passes the named arguments of its constants to their constructor out of sight of this walk.
        val keysMayNameMember = conversions.mayReachMember || member.owner.isEnum
        val keyUse = if (keysMayNameMember) MemberUse.UNPROVEN else MemberUse.OTHER
        return recorded + plainMapKeys.map { MemberNameSite.Reference(it, keyUse) }
    }

    override fun getSourceUnit(): SourceUnit? = null

    override fun visitClass(node: ClassNode) {
        within(MemberScope(node)) {
            if (receivers.isRelated(node)) namesInAnnotations(node)
            super.visitClass(node)
        }
    }

    override fun visitConstructorOrMethod(node: MethodNode, isConstructor: Boolean) {
        if (node.name == name) recorded += MemberNameSite.OfMethod(node)
        if (node.parameters.orEmpty().any { it.annotations.any { on -> on.classNode.nameWithoutPackage in NAMED } }) {
            conversions.noteAny()
        }
        within(MemberScope(node.declaringClass ?: scope.type, node.isStatic)) {
            node.parameters.orEmpty().forEach(::parameter)
            val returned = MapTarget.of(node.returnType)
            if (!isConstructor && node.code != null) {
                ReturnAdder { conversions.note(returned, it.expression, scope) }.visitMethod(node)
            }
            becoming(returned) { super.visitConstructorOrMethod(node, isConstructor) }
        }
    }

    override fun visitField(node: FieldNode) {
        if (node.name == name && node !== member) recorded += MemberNameSite.OfField(node)
        within(scope.copy(isStatic = node.isStatic)) {
            converted(MapTarget.of(node.declaredType()), node.initialExpression) { super.visitField(node) }
        }
    }

    /** The field of a property carries its annotations and its initial value, so only written accessors are left. */
    override fun visitProperty(node: PropertyNode) {
        node.getterBlock?.visit(this)
        node.setterBlock?.visit(this)
    }

    override fun visitAnnotations(node: AnnotatedNode) {
        node.annotations.forEach { annotation ->
            annotation.members[name]?.let { recorded += MemberNameSite.OfAnnotationMember(annotation, it) }
        }
        super.visitAnnotations(node)
    }

    override fun visitVariableExpression(expression: VariableExpression) {
        if (expression.name == name) record(expression, variableUse(expression.accessedVariable))
        super.visitVariableExpression(expression)
    }

    override fun visitDeclarationExpression(expression: DeclarationExpression) {
        val declared = if (expression.isMultipleAssignmentDeclaration) {
            expression.tupleExpression.expressions
        } else {
            listOf(expression.variableExpression)
        }
        val types = declared.map { MapTarget.of((it as? Variable)?.declaredType()) }
        converted(mostUncertain(types), expression.rightExpression) { super.visitDeclarationExpression(expression) }
    }

    override fun visitBinaryExpression(expression: BinaryExpression) {
        val left = expression.leftExpression
        if (expression.operation.type == Types.LEFT_SQUARE_BRACKET) quoted(left, expression.rightExpression)
        if (!expression.isAssignment() || expression is DeclarationExpression) {
            super.visitBinaryExpression(expression)
            return
        }
        written += left
        converted(assignmentTarget(left), expression.rightExpression) { super.visitBinaryExpression(expression) }
    }

    override fun visitPrefixExpression(expression: PrefixExpression) {
        written += expression.expression
        super.visitPrefixExpression(expression)
    }

    override fun visitPostfixExpression(expression: PostfixExpression) {
        written += expression.expression
        super.visitPostfixExpression(expression)
    }

    override fun visitCastExpression(expression: CastExpression) {
        converted(MapTarget.of(expression.type), expression.expression) { super.visitCastExpression(expression) }
    }

    override fun visitPropertyExpression(expression: PropertyExpression) {
        property(expression)
        super.visitPropertyExpression(expression)
    }

    override fun visitAttributeExpression(expression: AttributeExpression) {
        property(expression)
        super.visitAttributeExpression(expression)
    }

    override fun visitMethodPointerExpression(expression: MethodPointerExpression) {
        if ((expression.methodName as? ConstantExpression)?.value == "new") conversions.noteAny()
        super.visitMethodPointerExpression(expression)
    }

    override fun visitMethodCallExpression(call: MethodCallExpression) {
        val method = call.methodAsString
        val arguments = call.arguments.values()
        if (method == name) record(call.method, calls.use(call, scope))
        if (method in PROPERTY_METHODS) arguments.firstOrNull()?.let { quoted(call.objectExpression, it) }
        if (method == "asType") conversions.noteAny()
        call.objectExpression.visit(this)
        call.method.visit(this)
        val constructs = method in CONSTRUCTING_METHODS
        val delegating = scope.copy(inClosure = true, delegates = scope.delegates + call.delegate())
        arguments.forEach { argument ->
            when {
                constructs -> converted(MapTarget.Unknown, argument) { argument.visit(this) }
                argument is ClosureExpression -> within(delegating) { argument.visit(this) }
                else -> becoming(MapTarget.Unchanged) { argument.visit(this) }
            }
        }
    }

    override fun visitStaticMethodCallExpression(call: StaticMethodCallExpression) {
        if (call.method == name) recorded += MemberNameSite.OfStaticCall(call)
        call.arguments.values().forEach { becoming(MapTarget.Unchanged) { it.visit(this) } }
    }

    override fun visitConstructorCallExpression(call: ConstructorCallExpression) {
        val arguments = call.arguments.values()
        val constructed = MapTarget.of(if (call.isSpecialCall) scope.type else call.type)
        // Only a lone argument, or a map before the others, can become the properties of the object.
        if (arguments.size == 1 || arguments.any { it is SpreadExpression }) {
            conversions.note(constructed, arguments.first(), scope)
        }
        arguments.forEach { argument ->
            becoming(if (argument is MapExpression) constructed else MapTarget.Unchanged) { argument.visit(this) }
        }
    }

    override fun visitMapExpression(expression: MapExpression) {
        val becomes = target
        expression.mapEntryExpressions.forEach { entry ->
            val key = entry.keyExpression
            if (key is ConstantExpression && key.value == name) {
                val use = conversions.keyUse(becomes)
                if (use == null) plainMapKeys += key else record(key, use)
            }
            becoming(MapTarget.Unchanged) { key.visit(this) }
            val entryTarget = conversions.entryTarget(becomes, (key as? ConstantExpression)?.value as? String)
            converted(entryTarget, entry.valueExpression) { entry.valueExpression.visit(this) }
        }
    }

    override fun visitClosureExpression(expression: ClosureExpression) {
        val enclosing = if (delegates.setsStrategy) scope.delegates + null else scope.delegates
        within(scope.copy(inClosure = true, delegates = enclosing)) {
            expression.parameters.orEmpty().forEach(::parameter)
            super.visitClosureExpression(expression)
        }
    }

    override fun visitCatchStatement(statement: CatchStatement) {
        statement.variable?.let(::parameter)
        super.visitCatchStatement(statement)
    }

    override fun visitForLoop(loop: ForStatement) {
        val variable = loop.variable?.takeUnless { it === ForStatement.FOR_LOOP_DUMMY }
        variable?.let(::parameter)
        converted(MapTarget.of(variable?.declaredType()), loop.collectionExpression) {
            loop.collectionExpression.visit(this)
        }
        loop.loopBlock.visit(this)
    }

    private fun parameter(parameter: Parameter) {
        if (parameter.name == name) recorded += MemberNameSite.OfParameter(parameter)
        visitAnnotations(parameter)
        converted(MapTarget.of(parameter.declaredType()), parameter.initialExpression) {
            parameter.initialExpression?.visit(this)
        }
    }

    private fun property(expression: PropertyExpression) {
        if (expression.propertyAsString != name) return
        record(expression.property, receivers.use(expression, scope, isWritten = expression in written))
    }

    /** `c['count']` and `c.getProperty('count')`: the name is part of a string, which the rename does not edit. */
    private fun quoted(receiver: Expression, key: Expression) {
        if (key !is ConstantExpression || key.value != name) return
        if (receivers.use(receiver, scope) != MemberUse.OTHER) record(key, MemberUse.UNPROVEN)
    }

    /** `@ToString(excludes = 'count')`: a transform reads property names from strings. */
    private fun namesInAnnotations(node: ClassNode) {
        node.annotations.flatMap { it.members.values }
            .flatMap { value -> (value as? ListExpression)?.expressions ?: listOf(value) }
            .filter { it is ConstantExpression && name in it.value.toString().split(SEPARATORS) }
            .forEach { record(it, MemberUse.UNPROVEN) }
    }

    private fun variableUse(variable: Variable?): MemberUse = when (variable) {
        // The parameters of a compact constructor are the components of the record.
        is Parameter -> if (calls.isRecord && scope.type === member.owner) MemberUse.UNPROVEN else MemberUse.OTHER
        is VariableExpression -> MemberUse.OTHER
        else -> fieldUse(lexicalUse(variable))
    }

    /** What the enclosing classes say a name is that no local variable or parameter declares. */
    private fun lexicalUse(variable: Variable?): MemberUse = when {
        variable == null || variable is DynamicVariable -> MemberUse.UNPROVEN
        variable === member || (variable as? PropertyNode)?.field === member -> MemberUse.MEMBER
        else -> MemberUse.OTHER
    }

    private fun fieldUse(lexical: MemberUse): MemberUse = when {
        scope.delegates.isNotEmpty() -> delegateUse(lexical)
        // In a closure or a subclass the name may be read through an accessor, which keeps its own name.
        lexical == MemberUse.MEMBER && receivers.hasAccessor && !readsFieldDirectly() -> MemberUse.UNPROVEN
        else -> lexical
    }

    private fun readsFieldDirectly(): Boolean = !scope.inClosure && scope.type === member.owner

    private fun delegateUse(lexical: MemberUse): MemberUse {
        val delegate = scope.delegates.singleOrNull() ?: return MemberUse.UNPROVEN
        val use = receivers.use(delegate, scope.copy(delegates = emptyList()))
        return if (use == MemberUse.OTHER && lexical != MemberUse.OTHER) MemberUse.UNPROVEN else use
    }

    private fun MethodCallExpression.delegate(): List<Expression?> = when {
        delegates.delegatesToReceiver(this) -> listOf(objectExpression)
        delegates.delegatesElsewhere(this, receivers.typeOf(objectExpression, scope)) -> listOf(null)
        else -> emptyList()
    }

    private fun assignmentTarget(left: Expression): MapTarget = when (left) {
        is TupleExpression -> mostUncertain(left.expressions.map(::assignmentTarget))
        is VariableExpression -> {
            val variable = left.accessedVariable
            if (variable == null || variable is DynamicVariable) {
                MapTarget.Unknown
            } else {
                MapTarget.of(variable.declaredType())
            }
        }
        is PropertyExpression -> {
            val receiver = receivers.typeOf(left.objectExpression, scope)
            val property = left.propertyAsString?.let { receiver?.memberNamed(it) }
            when {
                receiver?.isMap() == true -> MapTarget.Unchanged
                property == null -> MapTarget.Unknown
                else -> MapTarget.of(property.declaredType())
            }
        }
        // `list[0] = value` and `map[key] = value` store the value as it is; an array converts it.
        is BinaryExpression -> {
            val receiver = receivers.typeOf(left.leftExpression, scope)
            if (receiver == null) MapTarget.Unknown else MapTarget.of(receiver.componentType)
        }
        else -> MapTarget.Unknown
    }

    private fun mostUncertain(targets: List<MapTarget>): MapTarget = targets.firstOrNull { it == MapTarget.Unknown }
        ?: targets.firstOrNull { it is MapTarget.Typed && receivers.isRelated(it.type) }
        ?: targets.firstOrNull { it is MapTarget.Typed }
        ?: MapTarget.Unchanged

    private fun record(node: ASTNode, use: MemberUse) {
        recorded += MemberNameSite.Reference(node, use)
    }

    private inline fun within(inner: MemberScope, visit: () -> Unit) {
        val outer = scope
        scope = inner
        visit()
        scope = outer
    }

    private inline fun becoming(inner: MapTarget, visit: () -> Unit) {
        val outer = target
        target = inner
        visit()
        target = outer
    }

    private inline fun converted(inner: MapTarget, value: Expression?, visit: () -> Unit) {
        conversions.note(inner, value, scope)
        becoming(inner, visit)
    }

    private companion object {
        /** Methods whose named arguments set properties of the object they return. */
        val CONSTRUCTING_METHODS = setOf("newInstance", "copyWith")

        /** Methods whose first argument names a property. */
        val PROPERTY_METHODS = setOf("getProperty", "setProperty", "getAt", "putAt")

        /** Annotations that make named arguments of a call the properties of a parameter. */
        val NAMED = setOf("NamedDelegate", "NamedParam", "NamedParams")
        val SEPARATORS = Regex("[,\\s]+")
    }
}

/** The arguments of a call, without the tuple that holds them. */
private fun Expression.values(): List<Expression> = (this as? TupleExpression)?.expressions ?: listOf(this)
