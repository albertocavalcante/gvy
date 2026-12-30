// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.DynamicVariable
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.Variable
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.GStringExpression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import java.net.URI

/**
 * How a [MethodCallExpression] is dispatched relative to an enclosing Groovy script.
 * No compiler AST nodes are exposed by this result.
 */
enum class ScriptCallDispatch {
    /** Implicit-`this` or explicit-`this` call on an unshadowed script instance. */
    SCRIPT_THIS,

    /** Call on an explicit dynamically-typed receiver whose name is in the allowed receiver set. */
    DYNAMIC_RECEIVER,

    /** Qualified call on another receiver, safe/spread-safe call, non-script/static context, or shadowed name. */
    OTHER,
}

/** Receiver types whose calls Groovy dispatches dynamically (e.g. Jenkins `CpsScript` / `steps`). */
private val DYNAMIC_RECEIVER_TYPES = setOf(
    "java.lang.Object",
    "groovy.lang.Script",
    "org.jenkinsci.plugins.workflow.cps.CpsScript",
)

/**
 * Classifies [call] to distinguish unshadowed script `this` calls and explicit dynamic-receiver calls
 * (such as Jenkins `steps.sh(...)`) from qualified calls on unrelated receivers or shadowed local/class members.
 *
 * When [astModel] is null, receiver ownership is still checked while enclosing-class and lexical shadowing
 * checks are skipped.
 */
fun classifyScriptCall(
    call: MethodCallExpression,
    astModel: GroovyAstModel?,
    uri: URI,
    dynamicReceiverNames: Set<String> = emptySet(),
): ScriptCallDispatch {
    if (call.isSafe || call.isSpreadSafe) return ScriptCallDispatch.OTHER
    val methodName = call.methodAsString ?: return ScriptCallDispatch.OTHER
    val receiver = call.objectExpression as? VariableExpression
    return when {
        call.isImplicitThis || receiver?.isThisExpression == true ->
            classifyScriptThisCall(call, methodName, astModel, uri)
        receiver.isAllowedDynamicReceiver(dynamicReceiverNames, astModel) -> ScriptCallDispatch.DYNAMIC_RECEIVER
        else -> ScriptCallDispatch.OTHER
    }
}

private fun VariableExpression?.isAllowedDynamicReceiver(
    names: Set<String>,
    astModel: GroovyAstModel?,
): Boolean {
    if (this == null || isSuperExpression || name !in names) return false
    return isDynamicallyTypedReceiver(astModel)
}

private fun classifyScriptThisCall(
    call: MethodCallExpression,
    methodName: String,
    astModel: GroovyAstModel?,
    uri: URI,
): ScriptCallDispatch {
    if (astModel == null) return ScriptCallDispatch.SCRIPT_THIS
    val ancestors = generateSequence(astModel.getParent(call)) { astModel.getParent(it) }.toList()
    val enclosingMethod = ancestors.firstNotNullOfOrNull { it as? MethodNode }
    val enclosingType = ancestors.firstNotNullOfOrNull { it.declaringClassOrSelf() }
    val invalidOwner = (enclosingType != null && !enclosingType.isScriptSafe()) ||
        enclosingMethod?.isStatic == true
    if (invalidOwner) return ScriptCallDispatch.OTHER
    val candidateScripts = enclosingType?.let(::listOf) ?: scriptClassesOf(astModel, uri)
    val shadowed = candidateScripts.any { it.declaresCallableMember(methodName) } ||
        ancestors.any { it.declaresLexicalVariable(methodName) } ||
        isShadowedByScriptBodyLocal(enclosingMethod, candidateScripts, methodName)
    return if (shadowed) ScriptCallDispatch.OTHER else ScriptCallDispatch.SCRIPT_THIS
}

private fun VariableExpression.isDynamicallyTypedReceiver(astModel: GroovyAstModel?): Boolean {
    val variable: Variable = accessedVariable ?: this
    val dynamicallyTyped = variable is DynamicVariable ||
        variable.isDynamicTyped ||
        variable.originType.name in DYNAMIC_RECEIVER_TYPES
    return dynamicallyTyped && !(variable is VariableExpression && variable.hasConcreteInitializer(astModel))
}

private fun VariableExpression.hasConcreteInitializer(astModel: GroovyAstModel?): Boolean {
    val declaration = astModel?.getParent(this) as? DeclarationExpression ?: return false
    if (declaration.leftExpression !== this) return false
    return when (val initializer = declaration.rightExpression) {
        is ConstructorCallExpression, is MapExpression, is ListExpression, is GStringExpression -> true
        is ConstantExpression -> initializer.value != null
        else -> false
    }
}

private fun ASTNode.declaringClassOrSelf(): ClassNode? = when (this) {
    is ClassNode -> this
    is MethodNode -> declaringClass
    is FieldNode -> declaringClass
    is PropertyNode -> declaringClass
    else -> null
}

private fun ClassNode.declaresCallableMember(name: String): Boolean =
    methodsSafe(name).isNotEmpty() || getDeclaredField(name) != null || getProperty(name) != null

private fun ASTNode.declaresLexicalVariable(name: String): Boolean = when (this) {
    is ClosureExpression -> variableScope?.getDeclaredVariable(name) != null
    is BlockStatement -> variableScope?.getDeclaredVariable(name) != null
    is MethodNode -> variableScope?.getDeclaredVariable(name) != null
    else -> false
}

private fun isShadowedByScriptBodyLocal(
    enclosingMethod: MethodNode?,
    candidateScripts: List<ClassNode>,
    name: String,
): Boolean {
    val inScriptBody = enclosingMethod == null || enclosingMethod.isScriptBody
    return inScriptBody && candidateScripts.any { it.declaresScriptBodyLocal(name) }
}

private fun ClassNode.declaresScriptBodyLocal(name: String): Boolean {
    val block = module?.statementBlock
    if (block?.variableScope?.getDeclaredVariable(name) != null) return true
    val body = methods.firstOrNull { it.declaringClass === this && it.isScriptBody }
    return body?.variableScope?.getDeclaredVariable(name) != null
}

private fun scriptClassesOf(model: GroovyAstModel, documentUri: URI): List<ClassNode> =
    model.getAllClassNodes().filter { cls ->
        cls.isScriptSafe() && model.getUri(cls).let { it == null || it == documentUri }
    }
