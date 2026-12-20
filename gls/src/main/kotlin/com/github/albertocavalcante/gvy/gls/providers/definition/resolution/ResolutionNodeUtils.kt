// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition.resolution

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.gvy.gls.providers.LocalAssignments
import com.github.albertocavalcante.gvy.semantics.QualifiedClassName
import com.github.albertocavalcante.gvy.semantics.Receiver
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.receiverOf
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.DynamicVariable
import org.codehaus.groovy.ast.ImportNode
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.VariableExpression

/**
 * Class navigation needs a name written at the cursor. Never infer a class from an instance's
 * runtime type or walk to an enclosing class for an implicit receiver.
 */
internal fun referencedClass(node: ASTNode, model: GroovyAstModel? = null): QualifiedClassName? = when (node) {
    is ClassNode -> QualifiedClassName(node.name)
    // The type of a `super(...)` or `this(...)` call is a marker that reads as `java.lang.Object`.
    is ConstructorCallExpression -> QualifiedClassName(node.type.name).takeUnless { node.isSpecialCall }
    is ClassExpression -> QualifiedClassName(node.type.name)
    // ImportNode stores the member separately, even when it has the same spelling as its owner.
    is ImportNode -> node.className?.let(::QualifiedClassName)
    is MethodCallExpression -> receiverOf(node, { null }) { classCandidate(it, model) }.referenceName()
    is PropertyExpression -> receiverOf(node, { null }) { classCandidate(it, model) }.referenceName()
    is VariableExpression -> node.classCandidateName(model)
    // StaticMethodCallExpression can be a rewritten unqualified call with no class at the cursor.
    else -> null
}

private fun Receiver.referenceName(): QualifiedClassName? = when (this) {
    is Receiver.Resolved -> type
    is Receiver.ImplicitThis, Receiver.OwnerOrDelegate, is Receiver.Unknown -> null
}

private fun classCandidate(target: Expression, model: GroovyAstModel?): SemanticType =
    (target as? VariableExpression)?.classCandidateName(model)?.let { SemanticType.Known(it.value) }
        ?: SemanticType.Unknown("No explicit class reference")

/** A partial parse may still represent a class literal as an unbound variable. */
private fun VariableExpression.classCandidateName(model: GroovyAstModel?): QualifiedClassName? {
    val binding = accessedVariable
    if (binding != null && binding !is DynamicVariable) return null

    val declared = type
    val literal = declared?.takeIf { it.name == "java.lang.Class" }?.genericsTypes?.singleOrNull()?.type
    val candidate = when {
        declared != null && declared.matches(name) -> QualifiedClassName(declared.name)
        literal != null && literal.matches(name) -> QualifiedClassName(literal.name)
        isDynamicTyped && name.firstOrNull() in 'A'..'Z' -> QualifiedClassName(name)
        else -> null
    }
    return candidate?.takeUnless { model != null && LocalAssignments(model).hasValueBinding(this) }
}

private fun ClassNode.matches(spelling: String): Boolean = spelling == nameWithoutPackage || spelling == name
