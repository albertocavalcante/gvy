// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression

/**
 * What a `super(...)` or `this(...)` call runs: the constructor of the enclosing class's superclass, or of the
 * enclosing class, that takes these arguments. The call's own type is a marker that reads as `Object`. When the
 * arguments do not single one out, the only constructor, or else the class, stands for it. Null for `new T()`.
 */
fun ConstructorCallExpression.delegatedConstructor(visitor: GroovyAstModel): ASTNode? {
    if (!isSpecialCall) return null
    val enclosing = generateSequence(visitor.getParent(this)) { visitor.getParent(it) }
        .firstNotNullOfOrNull { (it as? ClassNode) ?: (it as? MethodNode)?.declaringClass } ?: return null
    val target = (if (isSuperCall) enclosing.unresolvedSuperClass else enclosing)?.redirect() ?: return null
    val constructors = target.declaredConstructors.filter { it.lineNumber > 0 }
    val arguments = (arguments as? TupleExpression)?.expressions.orEmpty()
    val sameCount = constructors.filter { it.parameters.size == arguments.size }
    val sameTypes = sameCount.filter { candidate ->
        candidate.parameters.indices.all { arguments[it].type.fits(candidate.parameters[it].type) }
    }
    return sameTypes.singleOrNull() ?: sameCount.singleOrNull() ?: constructors.singleOrNull() ?: target
}

/** Whether a value of this static type can be passed where [parameter] is declared; an untyped value always can. */
private fun ClassNode.fits(parameter: ClassNode): Boolean {
    val argument = ClassHelper.getWrapper(this)
    val declared = ClassHelper.getWrapper(parameter)
    return argument == ClassHelper.OBJECT_TYPE || argument == declared ||
        argument.isDerivedFrom(declared) || argument.implementsInterface(declared)
}
