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
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MapEntryExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression

/**
 * Whether this `new T(name: value)` call sets the properties its named arguments name. Groovy does that after running
 * the constructor without parameters, when the named arguments are all the call passes and no constructor of `T` takes
 * them as one map.
 */
fun ConstructorCallExpression.setsProperties(): Boolean {
    val constructed = type.redirect()
    // The constructor of an anonymous class passes its arguments on to its superclass.
    val isAnonymous = (constructed as? InnerClassNode)?.isAnonymous == true
    val passesOnlyMap = writtenArguments().singleOrNull() is MapExpression
    if (isSpecialCall || isAnonymous || !passesOnlyMap) return false
    val constructors = constructed.declaredConstructors
    val written = constructors.filter { it.lineNumber > 0 }
    val hasDefault = written.isEmpty() || written.any { it.ownParameters().isEmpty() }
    return hasDefault && constructors.none { it.mayTakeMap() && !constructed.generatesPropertySetter(it) }
}

/** The arguments the source passes: for an inner class Groovy puts the outer instance before them. */
internal fun ConstructorCallExpression.writtenArguments(): List<Expression> {
    val passed = (arguments as? TupleExpression)?.expressions ?: listOf(arguments)
    val first = passed.firstOrNull() as? VariableExpression
    return if (first?.isThisExpression == true && first.lineNumber <= 0) passed.drop(1) else passed
}

/** The parameters without the outer instance, which Groovy adds in front in an inner class. */
private fun ConstructorNode.ownParameters(): List<Parameter> = parameters.dropWhile { it.name == OUTER_INSTANCE }

/** Whether the constructor may run with a map as its only argument, the other parameters being left out. */
private fun ConstructorNode.mayTakeMap(): Boolean {
    val passed = ownParameters()
    return passed.withIndex().any { (index, candidate) ->
        val after = passed.drop(index + 1)
        val isVariable = candidate.type.isArray && after.all { it.hasInitialExpression() }
        val type = if (isVariable) candidate.type.componentType else candidate.type
        type.takesNamedArguments() &&
            passed.take(index).all { it.hasInitialExpression() } &&
            after.all { it.hasInitialExpression() || (it === passed.last() && it.type.isArray) }
    }
}

private fun ClassNode.takesNamedArguments(): Boolean =
    isDynamicOrObject() || isGenericsPlaceHolder || NAMED_ARGUMENTS.isOrExtends(this)

/**
 * Whether [constructor] is one that a transform generates to set a property for each key. Only the names Groovy gives
 * its parameter tell: `args` in `MapConstructorASTTransformation`, and `__namedArgs` in
 * `TupleConstructorASTTransformation`, for records. The `namedArgs` of `@NamedVariant` is not one of them: its keys are
 * the names of the parameters.
 */
private fun ClassNode.generatesPropertySetter(constructor: ConstructorNode): Boolean {
    val inheritsConstructors = annotations.any { it.classNode.nameWithoutPackage == "InheritConstructors" }
    val runsMore = annotations.any { "pre" in it.members || "post" in it.members }
    val parameter = constructor.parameters.lastOrNull()?.name
    val isGenerated = constructor.lineNumber <= 0 && parameter in GENERATED_MAPS
    return isGenerated && !inheritsConstructors && !runsMore && getDeclaredField(parameter) == null
}

/** The name `InnerClassCompletionVisitor` gives the parameter. */
private const val OUTER_INSTANCE = "\$p\$"

private val GENERATED_MAPS = setOf("args", "__namedArgs")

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
