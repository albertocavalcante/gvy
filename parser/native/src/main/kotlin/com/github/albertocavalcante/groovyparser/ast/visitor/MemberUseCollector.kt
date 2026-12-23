// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast.visitor

import com.github.albertocavalcante.groovyparser.ast.setsProperties
import com.github.albertocavalcante.groovyparser.ast.writtenArguments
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
import org.codehaus.groovy.ast.expr.ClassExpression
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
import org.codehaus.groovy.ast.stmt.ReturnStatement
import org.codehaus.groovy.classgen.ReturnAdder
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.syntax.Types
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
    private val written = IdentityHashMap<Expression, PropertyAccess>()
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
        val returned = MapTarget.of(node.returnType)
        within(MemberScope(node.declaringClass ?: scope.type, node.isStatic, returned)) {
            node.parameters.orEmpty().forEach(::parameter)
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
        if (!expression.isAssignment()) {
            becoming(MapTarget.Unchanged) { super.visitBinaryExpression(expression) }
            return
        }
        if (expression is DeclarationExpression) {
            super.visitBinaryExpression(expression)
            return
        }
        val isPlain = expression.operation.type == Types.EQUAL
        if (left is BinaryExpression) computedWrite(left.leftExpression, left.rightExpression)
        written[left] = if (isPlain) PropertyAccess.WRITE else PropertyAccess.UPDATE
        converted(assignmentTarget(left), expression.rightExpression) { super.visitBinaryExpression(expression) }
    }

    override fun visitPrefixExpression(expression: PrefixExpression) {
        written[expression.expression] = PropertyAccess.UPDATE
        super.visitPrefixExpression(expression)
    }

    override fun visitPostfixExpression(expression: PostfixExpression) {
        written[expression.expression] = PropertyAccess.UPDATE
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
        if (method in PROPERTY_METHODS) propertyMethod(call, arguments)
        if (method == "asType") conversions.noteAny()
        call.objectExpression.visit(this)
        call.method.visit(this)
        val constructs = method in CONSTRUCTING_METHODS
        if (constructs) {
            arguments.forEach { converted(MapTarget.Unknown, it) { it.visit(this) } }
        } else {
            arguments(arguments, call.delegating())
        }
    }

    /** Visits [values], and the closures among them in the scope [ofClosures]. */
    private fun arguments(values: List<Expression>, ofClosures: MemberScope) {
        values.forEach { value ->
            becoming(MapTarget.Unchanged) {
                if (value is ClosureExpression) within(ofClosures) { value.visit(this) } else value.visit(this)
            }
        }
    }

    private fun delegatingTo(delegate: Expression?): MemberScope = scope.copy(delegates = scope.delegates + delegate)

    override fun visitStaticMethodCallExpression(call: StaticMethodCallExpression) {
        if (call.method == name) recorded += MemberNameSite.OfStaticCall(call)
        arguments(call.arguments.values(), if (delegates.delegatesElsewhere(call)) delegatingTo(null) else scope)
    }

    override fun visitConstructorCallExpression(call: ConstructorCallExpression) {
        val arguments = call.writtenArguments()
        val constructed = MapTarget.of(if (call.isSpecialCall) scope.type else call.type)
        // Only a lone argument, or a map before the others, can become the properties of the object.
        if (arguments.size == 1 || arguments.any { it is SpreadExpression }) {
            conversions.note(constructed, arguments.first(), scope)
        }
        val (maps, others) = arguments.partition { it is MapExpression }
        val keyUse = receivers.useAsArgument(call.type).takeIf { call.setsProperties() }
        maps.forEach { map(it as MapExpression, constructed, keyUse) }
        arguments(others, if (delegates.delegatesElsewhere(call.type)) delegatingTo(null) else scope)
    }

    override fun visitMapExpression(expression: MapExpression) = map(expression, target)

    /** Visits a map that [becomes] something, where a key spelled like the member is [knownUse] when that is known. */
    private fun map(expression: MapExpression, becomes: MapTarget, knownUse: MemberUse? = null) {
        expression.mapEntryExpressions.forEach { entry ->
            val key = entry.keyExpression
            if (key is ConstantExpression && key.value == name) {
                val use = knownUse ?: conversions.keyUse(becomes)
                if (use == null) plainMapKeys += key else record(key, use)
            }
            becoming(MapTarget.Unchanged) { key.visit(this) }
            val entryTarget = conversions.entryTarget(becomes, (key as? ConstantExpression)?.value as? String)
            converted(entryTarget, entry.valueExpression) { entry.valueExpression.visit(this) }
        }
    }

    override fun visitClosureExpression(expression: ClosureExpression) {
        val enclosing = if (delegates.setsStrategy) scope.delegates + null else scope.delegates
        within(scope.copy(returned = MapTarget.Unchanged, inClosure = true, delegates = enclosing)) {
            expression.parameters.orEmpty().forEach(::parameter)
            super.visitClosureExpression(expression)
        }
    }

    /** The last statement of a method returns its value too, which [visitConstructorOrMethod] looks at. */
    override fun visitReturnStatement(statement: ReturnStatement) {
        conversions.note(scope.returned, statement.expression, scope)
        super.visitReturnStatement(statement)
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
        if (expression in written) computedWrite(expression.objectExpression, expression.property)
        if (expression.propertyAsString != name) return
        record(expression.property, receivers.use(expression, scope, written[expression] ?: PropertyAccess.READ))
    }

    /** `c['count']` and `c.getProperty('count')`: the name is part of a string, which the rename does not edit. */
    private fun quoted(receiver: Expression, key: Expression) {
        if (key !is ConstantExpression || key.value != name) return
        if (receivers.use(receiver, scope) != MemberUse.OTHER) record(key, MemberUse.UNPROVEN)
    }

    private fun propertyMethod(call: MethodCallExpression, arguments: List<Expression>) {
        val key = arguments.firstOrNull() ?: return
        quoted(call.objectExpression, key)
        if (call.methodAsString in WRITING_METHODS) computedWrite(call.objectExpression, key)
    }

    /** `c[key] = value` sets the property that [key] names when it runs, which may be a key of any map here. */
    private fun computedWrite(receiver: Expression, key: Expression) {
        val type = receivers.typeOf(receiver, scope)
        val isKnown = key is ConstantExpression || receivers.typeOf(key, scope)?.let(ClassHelper::isNumberType) == true
        val mayBeMember = if (type == null) receiver !is ClassExpression else receivers.isRelated(type)
        if (!isKnown && mayBeMember) conversions.noteAny()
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

    /** The scope of the closures this call is given. */
    private fun MethodCallExpression.delegating(): MemberScope = when {
        delegates.delegatesElsewhere(this, receivers.typeOf(objectExpression, scope)) -> delegatingTo(null)
        delegates.delegatesToReceiver(this) -> delegatingTo(objectExpression)
        else -> scope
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
        is PropertyExpression -> propertyTarget(left)
        // `list[0] = value` and `map[key] = value` store the value as it is; an array converts it.
        is BinaryExpression -> {
            val receiver = receivers.typeOf(left.leftExpression, scope)
            if (receiver == null) MapTarget.Unknown else MapTarget.of(receiver.componentType)
        }
        else -> MapTarget.Unknown
    }

    private fun propertyTarget(property: PropertyExpression): MapTarget {
        val receiver = receivers.typeOf(property.objectExpression, scope)
        val name = property.propertyAsString
        return if (receiver == null || name == null) MapTarget.Unknown else conversions.propertyTarget(receiver, name)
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
        val CONSTRUCTING_METHODS = setOf("newInstance", "copyWith", "invokeConstructor", "setProperties")

        /** Methods whose first argument names a property. */
        val PROPERTY_METHODS = setOf("getProperty", "setProperty", "hasProperty", "getAt", "putAt")

        val WRITING_METHODS = setOf("setProperty", "putAt")

        /** Annotations that make named arguments of a call the properties of a parameter. */
        val NAMED = setOf("NamedDelegate", "NamedParam", "NamedParams")
        val SEPARATORS = Regex("[,\\s]+")
    }
}

/** The arguments of a call, without the tuple that holds them. */
private fun Expression.values(): List<Expression> = (this as? TupleExpression)?.expressions ?: listOf(this)
