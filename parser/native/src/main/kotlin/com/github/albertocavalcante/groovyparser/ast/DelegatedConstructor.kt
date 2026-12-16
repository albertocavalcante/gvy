// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ConstructorNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.SpreadExpression
import org.codehaus.groovy.ast.expr.TupleExpression

/**
 * What a `super(...)` or `this(...)` call runs: the constructor of the enclosing class's superclass, or of the
 * enclosing class, that takes these arguments. The call's own type is a marker that reads as `Object`.
 *
 * A constructor is chosen only when it is the one whose parameter types are exactly the arguments' static types.
 * Groovy's own choice also widens, coerces and spreads; where that would decide, the only constructor with as many
 * parameters, the only other constructor, or else the class stands for it. Null for `new T()`.
 */
fun ConstructorCallExpression.delegatedConstructor(visitor: GroovyAstModel): ASTNode? {
    if (!isSpecialCall) return null
    val ancestors = generateSequence(visitor.getParent(this)) { visitor.getParent(it) }.toList()
    val caller = ancestors.firstOrNull { it is MethodNode }
    val enclosing = ancestors.firstNotNullOfOrNull { (it as? ClassNode) ?: (it as? MethodNode)?.declaringClass }
    val target = (if (isSuperCall) enclosing?.unresolvedSuperClass else enclosing)?.redirect() ?: return null
    // A constructor cannot delegate to itself.
    val constructors = target.declaredConstructors.filter { it.lineNumber > 0 && it !== caller }
    return constructors.matching(this).singleOrNull() ?: constructors.singleOrNull() ?: target
}

/**
 * The constructors a `new T(...)` call may run: the ones whose parameter types are exactly the arguments' static
 * types, else every one with as many parameters. Several are returned when the arguments do not single one out.
 * Empty for `super(...)` and `this(...)` (see [delegatedConstructor]) and when no constructor takes the arguments.
 */
fun ConstructorCallExpression.selectedConstructors(): List<ConstructorNode> {
    if (isSpecialCall) return emptyList()
    return type.redirect().declaredConstructors.filter { it.lineNumber > 0 }.matching(this)
}

/** The candidates that [call] may run, by exact static argument types, else by argument count alone. */
private fun List<ConstructorNode>.matching(call: ConstructorCallExpression): List<ConstructorNode> {
    val arguments = (call.arguments as? TupleExpression)?.expressions.orEmpty()
    // A spread argument stands for any number of arguments.
    val sameCount = if (arguments.any { it is SpreadExpression }) {
        emptyList()
    } else {
        filter { it.parameters.size == arguments.size }
    }
    val sameTypes = sameCount.filter { candidate ->
        candidate.parameters.indices.all { arguments[it].type.isExactly(candidate.parameters[it].type) }
    }
    return sameTypes.ifEmpty { sameCount }
}

/** Whether this static type is the declared one. An untyped value could be anything and rules no parameter out. */
private fun ClassNode.isExactly(parameter: ClassNode): Boolean {
    val argument = ClassHelper.getWrapper(this)
    return argument == ClassHelper.OBJECT_TYPE || argument == ClassHelper.getWrapper(parameter)
}
