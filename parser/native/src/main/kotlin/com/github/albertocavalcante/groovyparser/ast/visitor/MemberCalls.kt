// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast.visitor

import com.github.albertocavalcante.groovyparser.ast.isDynamicOrObject
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.SpreadExpression
import org.codehaus.groovy.ast.expr.TupleExpression

/** Decides what a call of a method named like [member] is: `c.action()` also runs the closure in a property. */
internal class MemberCalls(
    private val member: FieldNode,
    classes: List<ClassNode>,
    private val receivers: MemberReceivers,
) {
    /** A record has a method for each component, named like it. */
    val isRecord: Boolean = member.owner.isRecord ||
        member.owner.annotations.any { it.classNode.nameWithoutPackage in RECORD_ANNOTATIONS }

    /** A builder, which may be declared apart from the class it builds, has a method for each property. */
    private val hasBuilder = classes.any { type ->
        type.annotations.any { it.classNode.nameWithoutPackage == "Builder" }
    }

    private val holdsCallable = member.mayHoldCallable()

    fun use(call: MethodCallExpression, scope: MemberScope): MemberUse {
        // The transform generates the builder, so its type tells nothing about the class it builds.
        if (hasBuilder) return MemberUse.UNPROVEN
        if (call.mayReachDelegate(scope)) return MemberUse.UNPROVEN
        val mayReachMember = isRecord || (holdsCallable && !call.runsDeclaredMethod())
        val isElsewhere = !mayReachMember || receivers.use(call.objectExpression, scope) == MemberUse.OTHER
        return if (isElsewhere) MemberUse.OTHER else MemberUse.UNPROVEN
    }

    /** `static constraints = { title blank: false }`: whoever runs the closure may read the call as a property name. */
    private fun MethodCallExpression.mayReachDelegate(scope: MemberScope): Boolean {
        if (!isImplicitThis || !scope.inClosure) return false
        val enclosing = generateSequence(scope.type) { it.outerClass }
        return scope.delegates.isNotEmpty() || enclosing.none { it.getMethods(member.name).isNotEmpty() }
    }

    private fun MethodCallExpression.runsDeclaredMethod(): Boolean {
        val passed = (arguments as? TupleExpression)?.expressions.orEmpty()
        return passed.none { it is SpreadExpression } && member.owner.getMethods(member.name).any { method ->
            method.parameters.size == passed.size &&
                method.parameters.zip(passed).all { (parameter, argument) -> argument.type.fits(parameter.type) }
        }
    }

    private fun ClassNode.fits(parameter: ClassNode): Boolean =
        parameter.isDynamicOrObject() || ClassHelper.getWrapper(this).isOrExtends(ClassHelper.getWrapper(parameter))

    private companion object {
        val RECORD_ANNOTATIONS = setOf("RecordType", "RecordBase")
    }
}

/** Whether a call of the field's name may run its value. */
internal fun FieldNode.mayHoldCallable(): Boolean = originType.isDynamicOrObject() ||
    originType.isGenericsPlaceHolder ||
    originType.isOrExtends(ClassHelper.CLOSURE_TYPE) ||
    originType.getMethods("call").isNotEmpty()
