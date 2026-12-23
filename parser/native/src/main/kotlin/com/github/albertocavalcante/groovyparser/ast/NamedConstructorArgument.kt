// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import com.github.albertocavalcante.groovyparser.ast.visitor.memberNamed
import com.github.albertocavalcante.groovyparser.ast.visitor.propertyFieldOrSelf
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.MapEntryExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.TupleExpression

/**
 * Whether this `new T(name: value)` call sets the properties its named arguments name. A constructor of `T` that may
 * take the arguments as one map uses them as it likes; so does one a transform generates with an untyped parameter.
 */
fun ConstructorCallExpression.setsProperties(): Boolean {
    if (isSpecialCall) return false
    val (written, generated) = type.redirect().declaredConstructors.partition { it.lineNumber > 0 }
    val selected = selectedConstructors()
    val runsDefault = written.isEmpty() || (selected.isNotEmpty() && selected.all { it.parameters.isEmpty() })
    return runsDefault && generated.none { it.parameters.firstOrNull()?.type?.isDynamicOrObject() == true }
}

/** The field or property this node names as the key of a constructor's named argument; null for any other node. */
private fun ConstantExpression.namedConstructorProperty(visitor: GroovyAstModel): FieldNode? {
    val name = value as? String ?: return null
    // The model does not keep every map and entry as a parent, so the call says whether this is one of its keys.
    val call = generateSequence(visitor.getParent(this)) { visitor.getParent(it) }
        .dropWhile { it is MapEntryExpression || it is MapExpression || it is TupleExpression }
        .firstOrNull() as? ConstructorCallExpression
    return call?.takeIf { it.hasArgumentKey(this) && it.setsProperties() }?.type?.memberNamed(name)
}

/** Whether this node is the key of a constructor's named argument that sets [definition], a field or property. */
fun ASTNode.isNamedArgumentFor(definition: ASTNode, visitor: GroovyAstModel): Boolean {
    val property = (this as? ConstantExpression)?.namedConstructorProperty(visitor) ?: return false
    return property === definition.propertyFieldOrSelf()
}

/** Whether [key] is a key of a map this call is given, not of a map nested in it. */
private fun ConstructorCallExpression.hasArgumentKey(key: ASTNode): Boolean =
    (arguments as? TupleExpression)?.expressions.orEmpty()
        .any { argument -> argument is MapExpression && argument.mapEntryExpressions.any { it.keyExpression === key } }
