// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast.visitor

import com.github.albertocavalcante.groovyparser.api.internal.ast.implementsInterfaceSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.isDerivedFromSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.superClassChain
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.Variable
import org.codehaus.groovy.ast.expr.AttributeExpression
import org.codehaus.groovy.ast.expr.CastExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.GStringExpression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.TernaryExpression
import org.codehaus.groovy.ast.expr.VariableExpression

/** What a name in the source is to the member being renamed. */
enum class MemberUse {
    /** It names the member, so the rename edits it. */
    MEMBER,

    /** It is proven to name something else, so the rename leaves it alone. */
    OTHER,

    /** It may name the member, so the rename is refused. */
    UNPROVEN,
}

/**
 * Where code is read.
 *
 * @property type the class the code is written in
 * @property isStatic whether `this` is the class itself there (a static method or initializer)
 * @property inClosure whether a closure encloses the code, so that names are looked up at run time
 * @property delegates for each enclosing closure that looks a bare name up in a delegate first: the delegate, or null
 *   when it is not known
 */
internal data class MemberScope(
    val type: ClassNode,
    val isStatic: Boolean = false,
    val inClosure: Boolean = false,
    val delegates: List<Expression?> = emptyList(),
)

/** A value of [type], or [type] itself when [isClass] (`Limits.MIN`). */
private data class Receiver(val type: ClassNode, val isClass: Boolean = false)

/**
 * Decides whether an access on a receiver reaches [member]. Only a type the source states counts: a declared type, a
 * cast, a constructor call, or an untyped variable the document assigns only once, see [InitialisedVariables].
 */
internal class MemberReceivers(
    private val member: FieldNode,
    private val classes: List<ClassNode>,
    private val initialisedType: (Variable) -> ClassNode?,
) {
    private val owner: ClassNode = member.owner.redirect()
    private val accessors = MemberAccessors(member.name)

    /** What `receiver.name` is; [isWritten] when it is assigned, which calls a setter and not a getter. */
    fun use(access: PropertyExpression, scope: MemberScope, isWritten: Boolean): MemberUse {
        val receiver = access.objectExpression
        val known = receiverOf(receiver, scope)
        val isOnThis = receiver is VariableExpression && receiver.isThisExpression && !scope.inClosure
        return when {
            access.isSpreadSafe || known == null -> MemberUse.UNPROVEN
            known.isClass -> useOnClass(known.type)
            access is AttributeExpression || (isOnThis && known.type.getDeclaredField(member.name) != null) ->
                useOf(known.type.memberNamed(member.name)) ?: MemberUse.UNPROVEN
            else -> useOnInstance(known.type, isWritten)
        }
    }

    /** What the name of the member is when it is looked up on the value of [receiver]. */
    fun use(receiver: Expression, scope: MemberScope): MemberUse {
        val known = receiverOf(receiver, scope) ?: return MemberUse.UNPROVEN
        return if (known.isClass) useOnClass(known.type) else useOnInstance(known.type, isWritten = null)
    }

    /** Whether a method declared in the hierarchy of the member's class may stand for an access to it. */
    val hasAccessor: Boolean = classes.filter { isRelated(it) }.any { type ->
        type.redirect().withSuperTypes().any { accessors.anyDeclaredIn(it) }
    }

    /** Whether a value of [type] and one of the member's class may be the same object. */
    fun isRelated(type: ClassNode): Boolean = type.isOrExtends(owner) || owner.isOrExtends(type)

    /** The type of [expression] where the source states it, a class itself excluded; null otherwise. */
    fun typeOf(expression: Expression, scope: MemberScope): ClassNode? =
        statedReceiver(expression, scope)?.takeUnless { it.isClass }?.type?.takeIf(::isConcreteKnownType)

    /** `Greeter.name` is the name of the class, not the property of its instances. */
    private fun useOnClass(type: ClassNode): MemberUse = when {
        !member.isStatic -> MemberUse.OTHER
        hasAccessor -> MemberUse.UNPROVEN
        else -> useOf(type.memberNamed(member.name)) ?: MemberUse.UNPROVEN
    }

    private fun useOnInstance(type: ClassNode, isWritten: Boolean?): MemberUse = when {
        type == ClassHelper.CLASS_Type -> if (member.isStatic) MemberUse.UNPROVEN else MemberUse.OTHER
        // A property of a map is one of its entries.
        type.isMap() -> if (isRelated(type)) MemberUse.UNPROVEN else MemberUse.OTHER
        isRelated(type) -> useOnRelated(type, isWritten)
        type.isInterface && classes.any { it.isOrExtends(type) && it.isOrExtends(owner) } -> MemberUse.UNPROVEN
        type.memberNamed(member.name) != null || accessors.readable(type) -> MemberUse.OTHER
        // A property of a list is read from its elements, and any other class may forward the access.
        else -> MemberUse.UNPROVEN
    }

    private fun useOnRelated(type: ClassNode, isWritten: Boolean?): MemberUse {
        val found = type.memberNamed(member.name)
        val isPrivate = !member.isProperty()
        val callsAccessor = isWritten != null && accessors.callable(type, isWritten)
        return when {
            // Outside its class a private field is reached only when no accessor stands for it.
            hasAccessor -> if (isPrivate && callsAccessor) MemberUse.OTHER else MemberUse.UNPROVEN
            found == null -> MemberUse.UNPROVEN
            // A private field hides neither a property above it nor one below it from other classes.
            found !== member -> if (found.isProperty() && isPrivate) MemberUse.OTHER else MemberUse.UNPROVEN
            isPrivate && owner.superClass?.memberNamed(member.name) != null -> MemberUse.UNPROVEN
            else -> MemberUse.MEMBER
        }
    }

    private fun useOf(found: FieldNode?): MemberUse? = when {
        found == null -> null
        found === member -> MemberUse.MEMBER
        else -> MemberUse.OTHER
    }

    private fun receiverOf(expression: Expression, scope: MemberScope): Receiver? =
        statedReceiver(expression, scope)?.takeIf { isConcreteKnownType(it.type) && !it.type.isArray }

    private fun statedReceiver(expression: Expression, scope: MemberScope): Receiver? = when (expression) {
        is VariableExpression -> variableReceiver(expression, scope)
        is ClassExpression -> Receiver(expression.type, isClass = true)
        is ConstructorCallExpression,
        is CastExpression,
        is ConstantExpression,
        is GStringExpression,
        is MapExpression,
        is ListExpression,
        is ClosureExpression,
        -> Receiver(expression.type)
        is PropertyExpression -> propertyReceiver(expression, scope)
        is MethodCallExpression -> methodReceiver(expression, scope)
        else -> null
    }

    private fun variableReceiver(expression: VariableExpression, scope: MemberScope): Receiver? = when {
        expression.isThisExpression -> Receiver(scope.type, scope.isStatic)
        expression.isSuperExpression -> scope.type.superClass?.let { Receiver(it, scope.isStatic) }
        else -> expression.accessedVariable?.let { variable ->
            val isField = variable is FieldNode || variable is PropertyNode
            if (isField && scope.delegates.isNotEmpty()) return null
            (variable.declaredType() ?: initialisedType(variable))?.let(::Receiver)
        }
    }

    private fun propertyReceiver(expression: PropertyExpression, scope: MemberScope): Receiver? {
        val target = expression.objectExpression
        val name = expression.propertyAsString
        val known = receiverOf(target, scope)
        return when {
            expression.isSpreadSafe || name == null -> null
            known != null && !known.isClass && known.type.isMap() -> null
            name == "class" -> Receiver(ClassHelper.CLASS_Type)
            name == "this" && target is ClassExpression -> Receiver(target.type)
            else -> known?.type?.memberNamed(name)?.declaredType()?.let(::Receiver)
        }
    }

    /** The return type that every method the call may run declares. */
    private fun methodReceiver(call: MethodCallExpression, scope: MemberScope): Receiver? {
        val name = call.methodAsString
        val isForwarded = call.isImplicitThis && scope.delegates.isNotEmpty()
        if (name == null || call.isSpreadSafe || isForwarded) return null
        if (name == "getClass") return Receiver(ClassHelper.CLASS_Type)
        val declared = receiverOf(call.objectExpression, scope)?.type?.getMethods(name).orEmpty()
        val type = declared.firstOrNull()?.returnType
        return type?.takeIf { declared.all { method -> method.returnType == it } }?.let(::Receiver)
    }

    /**
     * Whether the value of [expression] may be a map other than a literal written there, whose keys the walk judges by
     * their own position. Unknown types may be.
     */
    fun mayBeMap(expression: Expression, scope: MemberScope): Boolean = when (expression) {
        is MapExpression, is ConstantExpression -> false
        is ListExpression -> expression.expressions.any { mayBeMap(it, scope) }
        is TernaryExpression ->
            mayBeMap(expression.trueExpression, scope) || mayBeMap(expression.falseExpression, scope)
        else -> when (val type = typeOf(expression, scope)) {
            null -> true
            else -> type.isMap() || type.isArray || type.isOrExtends(ClassHelper.make(Iterable::class.java))
        }
    }
}

/** The methods Groovy calls for a read or write of the property [name] from outside its class. */
private class MemberAccessors(name: String) {
    private val capitalized = setOf(name.replaceFirstChar { it.uppercaseChar() }, name)
    private val getters = capitalized.flatMap { listOf("get$it", "is$it") }
    private val setters = capitalized.map { "set$it" }

    fun anyDeclaredIn(type: ClassNode): Boolean = isReadBy(type) || isWrittenBy(type)

    fun readable(type: ClassNode): Boolean = type.redirect().withSuperTypes().any(::isReadBy)

    /** [isWritten] tells an assignment from a read; `x.name += 1` is both, and is asked for as each. */
    fun callable(type: ClassNode, isWritten: Boolean): Boolean =
        type.redirect().withSuperTypes().any { if (isWritten) isWrittenBy(it) else isReadBy(it) }

    private fun isReadBy(type: ClassNode) = type.declares(getters, parameters = 0)

    private fun isWrittenBy(type: ClassNode) = type.declares(setters, parameters = 1)

    /** A method without a position in a source class is generated, for `@Delegate` from the class it forwards to. */
    private fun ClassNode.declares(names: List<String>, parameters: Int): Boolean =
        names.flatMap(::getDeclaredMethods).any { method: MethodNode ->
            method.parameters.size == parameters && (method.lineNumber > 0 || !isPrimaryClassNode)
        }
}

/** The type written in the variable's declaration; null for `def` and for a type parameter. */
internal fun Variable.declaredType(): ClassNode? = originType?.takeIf { !isDynamicTyped && isConcreteKnownType(it) }

/** The field behind a property is private, though the property is not. */
internal fun FieldNode.isProperty(): Boolean = !isPrivate || owner.properties.any { it.name == name }

internal fun ClassNode.isMap(): Boolean = isOrExtends(ClassHelper.MAP_TYPE)

internal fun ClassNode.isOrExtends(other: ClassNode): Boolean =
    redirect() === other.redirect() || this == other || isDerivedFromSafe(other) || implementsInterfaceSafe(other)

/** The field or property [name] means on this class: its own, else the nearest inherited one. */
internal fun ClassNode.memberNamed(name: String): FieldNode? =
    redirect().withSuperTypes().firstNotNullOfOrNull { it.getDeclaredField(name) }

/** This class, its superclasses from the nearest, then every interface. */
private fun ClassNode.withSuperTypes(): Sequence<ClassNode> {
    val classes = (sequenceOf(this) + superClassChain().map { it.redirect() }).distinct().toList()
    return classes.asSequence() + classes.asSequence().flatMap { it.allInterfaces }.map { it.redirect() }
}

/** Whether [candidate] is a resolved type the source states, not `def`, `Object` or a type parameter. */
fun isConcreteKnownType(candidate: ClassNode): Boolean {
    val isDynamic = ClassHelper.isDynamicTyped(candidate) ||
        candidate == ClassHelper.OBJECT_TYPE ||
        candidate.isGenericsPlaceHolder
    val isUnresolved = candidate.redirect() === candidate && !candidate.isPrimaryClassNode && !candidate.isResolved
    return !isDynamic && !isUnresolved
}
