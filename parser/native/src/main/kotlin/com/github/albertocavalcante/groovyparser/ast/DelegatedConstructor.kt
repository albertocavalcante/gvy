// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ConstructorNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.NamedArgumentListExpression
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
 * types, else every one that takes as many arguments (counting defaulted and variable-length parameters, spread and
 * named arguments). Several are returned when the arguments do not single one out.
 * Empty for `super(...)` and `this(...)` (see [delegatedConstructor]) and when no constructor takes the arguments.
 */
fun ConstructorCallExpression.selectedConstructors(): List<ConstructorNode> {
    if (isSpecialCall) return emptyList()
    return type.redirect().declaredConstructors.filter { it.lineNumber > 0 }.matching(this)
}

/**
 * The candidates that [call] may run: those whose parameters take as many arguments as the call passes (defaulted
 * parameters may be left out, a trailing array parameter takes any number), narrowed to the ones whose parameter
 * types are exactly the arguments' static types, and of those to the ones that need neither a default value nor
 * varargs expansion when there are any. A spread argument stands for any number of arguments, so every candidate
 * stays. Named arguments arrive as one leading map: the call runs the constructor that takes a map (else the
 * no-argument one), or one that takes it first. A map literal that no constructor takes runs the no-argument one.
 */
private fun List<ConstructorNode>.matching(call: ConstructorCallExpression): List<ConstructorNode> {
    val arguments = (call.arguments as? TupleExpression)?.expressions.orEmpty()
    if (arguments.any { it is SpreadExpression }) return this
    val passed = CallArguments(arguments)
    val sameCount = filter { passed.accepts(it.parameters.toList()) }
    return passed.constructorForMap(this, sameCount) ?: passed.narrow(sameCount)
}

/** The arguments of a call, with named ones (a leading map) set apart from the positional ones. */
private class CallArguments(private val all: List<Expression>) {
    private val named = all.firstOrNull() is NamedArgumentListExpression
    private val positional = if (named) all.drop(1) else all

    /** The parameters left for the positional arguments. */
    private fun List<Parameter>.positionalPart() = if (named) drop(1) else this

    fun accepts(parameters: List<Parameter>): Boolean = when {
        !named -> parameters.accepts(positional.size)
        parameters.isEmpty() -> positional.isEmpty()
        else -> parameters.first().type.takesMap() && parameters.drop(1).accepts(positional.size)
    }

    /**
     * The constructors that a map stands for, when it is not just another argument: named arguments alone run the one
     * that takes a map, else the one without parameters; a lone map literal that nothing takes runs the latter too.
     */
    fun constructorForMap(declared: List<ConstructorNode>, accepted: List<ConstructorNode>): List<ConstructorNode>? {
        val takingMap = accepted.filter { it.parameters.size == 1 && it.parameters[0].type.takesMap() }
        val lone = !named && all.singleOrNull() is MapExpression
        return when {
            named && positional.isEmpty() && takingMap.isNotEmpty() -> takingMap
            // With no constructor to fall back on, the map is an ordinary argument.
            lone && accepted.none { it.takesMapFirst() } ->
                declared.filter { it.parameters.isEmpty() }.takeIf { it.isNotEmpty() }
            else -> null
        }
    }

    /** The exactly typed candidates, else all; of those, the ones needing no default or varargs expansion. */
    fun narrow(accepted: List<ConstructorNode>): List<ConstructorNode> {
        val sameTypes = accepted.filter { candidate ->
            val parameters = candidate.parameters.toList().positionalPart()
            positional.indices.all { positional[it].type.isExactly(parameters.parameterTypeAt(it)) }
        }
        val fitting = sameTypes.ifEmpty { accepted }
        return fitting.filter { it.parameters.toList().positionalPart().takesExactly(positional) }.ifEmpty { fitting }
    }
}

/** Whether the first argument of this constructor may be a map. */
private fun ConstructorNode.takesMapFirst(): Boolean =
    parameters.isNotEmpty() && parameters.toList().parameterTypeAt(0).takesMap()

/** Whether these parameters take the arguments as they are: no default left out and no varargs expansion. */
private fun List<Parameter>.takesExactly(arguments: List<Expression>): Boolean =
    size == arguments.size && (lastOrNull()?.type?.isArray != true || arguments.last().type.isArray)

/** Whether [count] arguments fit these parameters: a trailing array takes any number, a default may be left out. */
private fun List<Parameter>.accepts(count: Int): Boolean {
    val fixed = if (lastOrNull()?.type?.isArray == true) dropLast(1) else this
    val required = fixed.count { !it.hasInitialExpression() }
    return count >= required && (fixed.size < size || count <= size)
}

/** The type that the argument at [index] is passed as: a trailing array's component takes the extra ones. */
private fun List<Parameter>.parameterTypeAt(index: Int): ClassNode {
    val last = lastOrNull()?.type
    return if (last != null && last.isArray && index >= size - 1) last.componentType else get(index).type
}

/** Whether a parameter of this type takes the map that named arguments are collected into. */
private fun ClassNode.takesMap(): Boolean = this == ClassHelper.OBJECT_TYPE || name == "Map" ||
    name == ClassHelper.MAP_TYPE.name || isDerivedFrom(ClassHelper.MAP_TYPE) ||
    implementsInterface(ClassHelper.MAP_TYPE)

/** Whether this static type is the declared one. An untyped value could be anything and rules no parameter out. */
private fun ClassNode.isExactly(parameter: ClassNode): Boolean {
    val argument = ClassHelper.getWrapper(this)
    return argument == ClassHelper.OBJECT_TYPE || argument == ClassHelper.getWrapper(parameter)
}
