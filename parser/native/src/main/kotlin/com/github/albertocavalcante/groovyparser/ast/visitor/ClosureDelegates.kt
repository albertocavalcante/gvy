// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast.visitor

import org.codehaus.groovy.ast.ClassCodeVisitorSupport
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.control.SourceUnit

/**
 * Which calls run their closure with a delegate that a bare name is looked up in first. `with` and its like do, and so
 * do methods and constructors that say so with `@DelegatesTo(strategy = ...)`. A method that does it without saying so
 * is not seen, unless this document sets the strategy itself or passes such a call a closure written elsewhere.
 */
internal class ClosureDelegates(private val classes: List<ClassNode>) {
    private val declaring: Set<String> = classes.flatMap {
        it.methods
    }.filter(::declaresStrategy).map { it.name }.toSet()

    /** Whether some closure here is given its strategy by name, which may be any closure of the document. */
    val setsStrategy: Boolean = StrategyFinder().also { finder -> classes.forEach(finder::visitClass) }.found

    fun delegatesToReceiver(call: MethodCallExpression): Boolean = call.methodAsString in DELEGATING_TO_RECEIVER

    /** Whether the delegate is not known: a `with` that [receiver] declares may run its closure as it likes. */
    fun delegatesElsewhere(call: MethodCallExpression, receiver: ClassNode?): Boolean {
        val declared = receiver?.getMethods(call.methodAsString.orEmpty()).orEmpty()
        val redefines = delegatesToReceiver(call) && declared.isNotEmpty()
        return redefines || call.methodAsString in declaring || declared.any(::declaresStrategy)
    }

    fun delegatesElsewhere(constructed: ClassNode): Boolean =
        constructed.redirect().declaredConstructors.any(::declaresStrategy)

    fun delegatesElsewhere(call: StaticMethodCallExpression): Boolean =
        call.method in declaring || call.ownerType.getMethods(call.method).any(::declaresStrategy)

    private fun declaresStrategy(method: MethodNode): Boolean = method.parameters.orEmpty().any { parameter ->
        parameter.annotations.any { it.classNode.nameWithoutPackage == "DelegatesTo" && "strategy" in it.members }
    }

    private inner class StrategyFinder : ClassCodeVisitorSupport() {
        var found = false

        override fun getSourceUnit(): SourceUnit? = null

        override fun visitMethodCallExpression(call: MethodCallExpression) {
            val delegates = delegatesToReceiver(call) || call.methodAsString in declaring
            val arguments = (call.arguments as? TupleExpression)?.expressions.orEmpty()
            if (delegates && arguments.any { it !is ClosureExpression && it !is ConstantExpression }) found = true
            super.visitMethodCallExpression(call)
        }

        override fun visitConstantExpression(expression: ConstantExpression) {
            if (expression.value in STRATEGY_NAMES) found = true
            super.visitConstantExpression(expression)
        }
    }

    private companion object {
        val DELEGATING_TO_RECEIVER = setOf("with", "tap", "identity")
        val STRATEGY_NAMES = setOf("resolveStrategy", "setResolveStrategy")
    }
}
