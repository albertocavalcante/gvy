// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast.visitor

import com.github.albertocavalcante.groovyparser.api.internal.ast.implementsInterfaceSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.isDerivedFromSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.superClassChain
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.Variable
import org.codehaus.groovy.ast.expr.CastExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.GStringExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.VariableExpression

/** What a name in the source is to the member being renamed. */
enum class MemberUse {
    /** It names the member, so the rename edits it. */
    MEMBER,

    /** It names something else, so the rename leaves it alone. */
    OTHER,

    /** It may name the member, so the rename is refused. */
    UNPROVEN,
}

/** The class whose code is read, and whether `this` is the class itself there (a static method or initializer). */
internal data class MemberScope(val type: ClassNode, val isStatic: Boolean)

/** A value of [type], or [type] itself when [isClass] (`Limits.MIN`). */
private data class Receiver(val type: ClassNode, val isClass: Boolean = false)

/**
 * Decides whether an access on a receiver reaches [member]. Only a type the source states counts: a declared type, a
 * cast, a constructor call, or an untyped variable the document assigns only once, see [InitialisedVariables].
 */
internal class MemberReceivers(private val member: FieldNode, private val initialisedType: (Variable) -> ClassNode?) {
    private val owner: ClassNode = member.owner.redirect()

    fun use(receiver: Expression, scope: MemberScope): MemberUse {
        val known = receiverOf(receiver, scope) ?: return MemberUse.UNPROVEN
        return if (known.isClass) useOnClass(known.type) else useOnInstance(known.type)
    }

    /** Whether a value converted to [type] may become an instance of the member's class. */
    fun mayConstruct(type: ClassNode?): Boolean =
        type != null && isConcreteKnownType(type) && (type.isOrExtends(owner) || owner.isOrExtends(type))

    /** Whether the value of [expression] has a stated type that a map may be converted to, see [mayConstruct]. */
    fun mayConstruct(expression: Expression, scope: MemberScope): Boolean =
        mayConstruct(receiverOf(expression, scope)?.takeUnless { it.isClass }?.type)

    /** `Greeter.name` is the name of the class, not the property of its instances. */
    private fun useOnClass(type: ClassNode): MemberUse = when {
        !member.isStatic -> MemberUse.OTHER
        else -> useOf(memberOf(type)) ?: MemberUse.UNPROVEN
    }

    private fun useOnInstance(type: ClassNode): MemberUse {
        val isRelated = type.isOrExtends(owner) || owner.isOrExtends(type)
        return when {
            type == ClassHelper.CLASS_Type -> if (member.isStatic) MemberUse.UNPROVEN else MemberUse.OTHER
            // A property of a map is one of its entries.
            type.isOrExtends(ClassHelper.MAP_TYPE) -> if (isRelated) MemberUse.UNPROVEN else MemberUse.OTHER
            else -> useOf(memberOf(type))
                ?: MemberUse.OTHER.takeIf { !isRelated && type.hasGetter() }
                // A property of a list is read from its elements; any other class may forward the access.
                ?: MemberUse.UNPROVEN
        }
    }

    private fun useOf(found: FieldNode?): MemberUse? = when {
        found == null -> null
        found === member -> MemberUse.MEMBER
        else -> MemberUse.OTHER
    }

    private fun receiverOf(expression: Expression, scope: MemberScope): Receiver? {
        val receiver = when (expression) {
            is VariableExpression -> variableReceiver(expression, scope)
            is ClassExpression -> Receiver(expression.type, isClass = true)
            is ConstructorCallExpression,
            is CastExpression,
            is ConstantExpression,
            is GStringExpression,
            is MapExpression,
            -> Receiver(expression.type)
            is PropertyExpression -> propertyReceiver(expression, scope)
            is MethodCallExpression ->
                Receiver(ClassHelper.CLASS_Type).takeIf { expression.methodAsString == "getClass" }
            else -> null
        }
        return receiver?.takeIf { isConcreteKnownType(it.type) && !it.type.isArray }
    }

    private fun variableReceiver(expression: VariableExpression, scope: MemberScope): Receiver? = when {
        expression.isThisExpression -> Receiver(scope.type, scope.isStatic)
        expression.isSuperExpression -> scope.type.superClass?.let { Receiver(it, scope.isStatic) }
        else -> expression.accessedVariable?.let { variable ->
            (variable.declaredType() ?: initialisedType(variable))?.let(::Receiver)
        }
    }

    private fun propertyReceiver(expression: PropertyExpression, scope: MemberScope): Receiver? {
        val target = expression.objectExpression
        return when {
            expression.isSpreadSafe -> null
            expression.propertyAsString == "class" -> Receiver(ClassHelper.CLASS_Type)
            expression.propertyAsString == "this" && target is ClassExpression -> Receiver(target.type)
            else -> receiverOf(target, scope)
                ?.takeUnless { it.type.isOrExtends(ClassHelper.MAP_TYPE) }
                ?.let { memberOf(it.type, expression.propertyAsString) }
                ?.declaredType()
                ?.let(::Receiver)
        }
    }

    /** The field or property [name] means on [type]: its own, else the nearest inherited one. */
    private fun memberOf(type: ClassNode, name: String? = member.name): FieldNode? {
        if (name == null) return null
        val classes = type.redirect().withSuperClasses().toList()
        return classes.firstNotNullOfOrNull { it.getDeclaredField(name) }
            ?: classes.asSequence().flatMap { it.allInterfaces }.firstNotNullOfOrNull { it.getDeclaredField(name) }
    }

    /** A getter without a position in a source class is generated, for `@Delegate` from the class it forwards to. */
    private fun ClassNode.hasGetter(): Boolean {
        val capitalized = member.name.replaceFirstChar { it.uppercaseChar() }
        val getters = listOf("get$capitalized", "is$capitalized")
        val declaring = redirect().withSuperClasses().flatMap { sequenceOf(it) + it.allInterfaces }
        return declaring.any { type ->
            getters.flatMap(type::getDeclaredMethods).any { method ->
                method.parameters.isEmpty() && (method.lineNumber > 0 || !type.isPrimaryClassNode)
            }
        }
    }
}

/** The type written in the variable's declaration; null for `def` and for a type parameter. */
private fun Variable.declaredType(): ClassNode? = originType?.takeIf { !isDynamicTyped && isConcreteKnownType(it) }

internal fun ClassNode.isOrExtends(other: ClassNode): Boolean =
    redirect() === other.redirect() || this == other || isDerivedFromSafe(other) || implementsInterfaceSafe(other)

private fun ClassNode.withSuperClasses(): Sequence<ClassNode> =
    (sequenceOf(this) + superClassChain().map { it.redirect() }).distinct()

/** Whether [candidate] is a resolved type the source states, not `def`, `Object` or a type parameter. */
fun isConcreteKnownType(candidate: ClassNode): Boolean {
    val isDynamic = ClassHelper.isDynamicTyped(candidate) ||
        candidate == ClassHelper.OBJECT_TYPE ||
        candidate.isGenericsPlaceHolder
    val isUnresolved = candidate.redirect() === candidate && !candidate.isPrimaryClassNode && !candidate.isResolved
    return !isDynamic && !isUnresolved
}
