// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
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
    val arguments = (arguments as? TupleExpression)?.expressions.orEmpty()
    // A spread argument stands for any number of arguments.
    val sameCount = if (arguments.any { it is SpreadExpression }) {
        emptyList()
    } else {
        constructors.filter { it.parameters.size == arguments.size }
    }
    val sameTypes = sameCount.filter { candidate ->
        candidate.parameters.indices.all { arguments[it].type.isExactly(candidate.parameters[it].type) }
    }
    return sameTypes.singleOrNull() ?: sameCount.singleOrNull() ?: constructors.singleOrNull() ?: target
}

/** Whether this static type is the declared one. An untyped value could be anything and rules no parameter out. */
private fun ClassNode.isExactly(parameter: ClassNode): Boolean {
    val argument = ClassHelper.getWrapper(this)
    return argument == ClassHelper.OBJECT_TYPE || argument == ClassHelper.getWrapper(parameter)
}
