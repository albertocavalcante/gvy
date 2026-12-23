// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.references

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.SymbolTable
import com.github.albertocavalcante.groovyparser.ast.delegatedConstructor
import com.github.albertocavalcante.groovyparser.ast.isNamedArgumentFor
import com.github.albertocavalcante.groovyparser.ast.resolveToDefinition
import com.github.albertocavalcante.groovyparser.ast.selectedConstructors
import com.github.albertocavalcante.gvy.gls.utils.declaredName
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.expr.ConstructorCallExpression

/**
 * Whether this call runs [constructor]: a `super(...)` or `this(...)` call, if it is the one it delegates to; a
 * `new T(...)` call, if it is among the ones its arguments may select.
 */
internal fun ConstructorCallExpression.runs(constructor: MethodNode, visitor: GroovyAstModel): Boolean =
    if (isSpecialCall) {
        delegatedConstructor(visitor) === constructor
    } else {
        selectedConstructors().any { it === constructor }
    }

/**
 * The identifier that stands for [definition] at this node: for a `super(...)` or `this(...)` call that runs a
 * constructor, the keyword; otherwise the declared name.
 */
internal fun ASTNode.referenceName(definition: ASTNode): String? = when {
    this !is ConstructorCallExpression || !isSpecialCall || (definition as? MethodNode)?.isConstructor != true ->
        definition.declaredName()
    isSuperCall -> "super"
    else -> "this"
}

/**
 * The definition this node refers to, as a reference to [target] sees it. A constructor call resolves to its class
 * elsewhere; against a constructor target it is that constructor when it runs it, and nothing otherwise. The key of
 * a named argument (`new T(name: value)`) is a reference to the property it sets.
 */
internal fun ASTNode.resolveReferenceTarget(
    target: ASTNode,
    visitor: GroovyAstModel,
    symbolTable: SymbolTable,
): ASTNode? = when {
    this is ConstructorCallExpression && target is MethodNode && target.isConstructor ->
        target.takeIf { runs(it, visitor) }
    isNamedArgumentFor(target, visitor) -> target
    else -> resolveToDefinition(visitor, symbolTable, strict = false)
}
