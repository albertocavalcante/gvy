// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import com.github.albertocavalcante.groovyparser.ast.visitor.isOrExtends
import com.github.albertocavalcante.groovyparser.ast.visitor.memberNamed
import com.github.albertocavalcante.groovyparser.ast.visitor.propertyFieldOrSelf
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ConstructorNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.InnerClassNode
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.MapEntryExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.TupleExpression

/**
 * Whether this `new T(name: value)` call sets the properties its named arguments name. Groovy does that after running
 * the constructor without parameters, and only when no constructor of `T` takes the arguments as one map.
 */
fun ConstructorCallExpression.setsProperties(): Boolean {
    val constructed = type.redirect()
    // The constructor of an anonymous class passes its arguments on to its superclass.
    if (isSpecialCall || (constructed as? InnerClassNode)?.isAnonymous == true) return false
    val constructors = constructed.declaredConstructors
    val written = constructors.filter { it.lineNumber > 0 }
    val hasDefault = written.isEmpty() || written.any { it.parameters.isEmpty() }
    return hasDefault && constructors.none { it.mayTakeMap() && !constructed.generatesPropertySetter(it) }
}

/** Whether the constructor may run with a map as its only argument, the other parameters being left out. */
private fun ConstructorNode.mayTakeMap(): Boolean = parameters.any { candidate ->
    val others = parameters.filter { it !== candidate }
    val isVariable = candidate === parameters.last() && candidate.type.isArray
    val type = if (isVariable) candidate.type.componentType else candidate.type
    val takesMap = type.isDynamicOrObject() || type.isGenericsPlaceHolder || NAMED_ARGUMENTS.isOrExtends(type)
    takesMap && others.all { it.hasInitialExpression() || (it === parameters.last() && it.type.isArray) }
}

/** Whether [constructor] is the one `@MapConstructor` and the like generate, which sets a property for each key. */
private fun ClassNode.generatesPropertySetter(constructor: ConstructorNode): Boolean {
    val inheritsConstructors = annotations.any { it.classNode.nameWithoutPackage == "InheritConstructors" }
    val runsMore = annotations.any { "pre" in it.members || "post" in it.members }
    val isGenerated = constructor.lineNumber <= 0 && constructor.parameters.singleOrNull()?.name == "args"
    return isGenerated && !inheritsConstructors && !runsMore && getDeclaredField("args") == null
}

/** What Groovy passes for named arguments. */
private val NAMED_ARGUMENTS: ClassNode = ClassHelper.make(LinkedHashMap::class.java)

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
