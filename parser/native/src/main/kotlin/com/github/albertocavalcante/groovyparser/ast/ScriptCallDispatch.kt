// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.DynamicVariable
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.Variable
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.GStringExpression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.ast.stmt.ExpressionStatement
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
        receiver.isAllowedDynamicReceiver(dynamicReceiverNames, astModel, uri) -> ScriptCallDispatch.DYNAMIC_RECEIVER
        else -> ScriptCallDispatch.OTHER
    }
}

private fun VariableExpression?.isAllowedDynamicReceiver(
    names: Set<String>,
    astModel: GroovyAstModel?,
    uri: URI,
): Boolean {
    if (this == null || isSuperExpression || name !in names) return false
    return isDynamicallyTypedReceiver(astModel, uri)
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

private fun VariableExpression.isDynamicallyTypedReceiver(astModel: GroovyAstModel?, uri: URI): Boolean {
    val variable: Variable = accessedVariable ?: findVisibleVariable(this, astModel, uri) ?: this
    val dynamicallyTyped = variable is DynamicVariable ||
        variable.isDynamicTyped ||
        variable.originType.name in DYNAMIC_RECEIVER_TYPES
    return dynamicallyTyped && !(variable is VariableExpression && variable.hasConcreteInitializer(astModel))
}

private fun findVisibleVariable(expr: VariableExpression, astModel: GroovyAstModel?, uri: URI): Variable? {
    if (astModel == null) return null
    val ancestors = generateSequence(astModel.getParent(expr)) { astModel.getParent(it) }.toList()
    return ancestors.firstNotNullOfOrNull { it.declaredVariableInScope(expr.name) }
        ?: findScriptBodyVariableIfVisible(ancestors, expr.name, astModel, uri)
}

private fun findScriptBodyVariableIfVisible(
    ancestors: List<ASTNode>,
    name: String,
    astModel: GroovyAstModel,
    uri: URI,
): Variable? {
    val enclosingMethod = ancestors.firstNotNullOfOrNull { it as? MethodNode }
    val enclosingType = ancestors.firstNotNullOfOrNull { it.declaringClassOrSelf() }
    val inScriptBody = (enclosingType == null || enclosingType.isScriptSafe()) &&
        (enclosingMethod == null || enclosingMethod.isScriptBody)
    if (!inScriptBody) return null
    val moduleBlock = ancestors.firstNotNullOfOrNull { (it as? ModuleNode)?.statementBlock }
    val scripts = enclosingType?.let(::listOf) ?: scriptClassesOf(astModel, uri)
    return moduleBlock?.declaredVariableInBlock(name)
        ?: scripts.firstNotNullOfOrNull { it.findScriptBodyVariable(name) }
}

private fun ASTNode.declaredVariableInScope(name: String): Variable? = when (this) {
    is BlockStatement -> variableScope?.getDeclaredVariable(name) ?: declaredVariableInBlock(name)
    is ClosureExpression ->
        variableScope?.getDeclaredVariable(name) ?: parameters?.firstOrNull { it.name == name }
    is MethodNode ->
        variableScope?.getDeclaredVariable(name)
            ?: parameters.firstOrNull { it.name == name }
            ?: (code as? BlockStatement)?.declaredVariableInBlock(name)
    is ClassNode -> getDeclaredField(name) ?: getProperty(name)
    else -> null
}

private fun BlockStatement.declaredVariableInBlock(name: String): VariableExpression? =
    statements.firstNotNullOfOrNull { (it as? ExpressionStatement)?.expression?.declaredVariableNamed(name) }

private fun Expression.declaredVariableNamed(name: String): VariableExpression? {
    val declaration = this as? DeclarationExpression ?: return null
    return when (val left = declaration.leftExpression) {
        is VariableExpression -> left.takeIf { it.name == name }
        is TupleExpression ->
            left.expressions.filterIsInstance<VariableExpression>().firstOrNull { it.name == name }
        else -> null
    }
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
    is ClosureExpression ->
        variableScope?.getDeclaredVariable(name) != null || parameters?.any { it.name == name } == true
    is BlockStatement ->
        variableScope?.getDeclaredVariable(name) != null || declaredVariableInBlock(name) != null
    is MethodNode ->
        variableScope?.getDeclaredVariable(name) != null || parameters.any { it.name == name }
    else -> false
}

private fun isShadowedByScriptBodyLocal(
    enclosingMethod: MethodNode?,
    candidateScripts: List<ClassNode>,
    name: String,
): Boolean {
    val inScriptBody = enclosingMethod == null || enclosingMethod.isScriptBody
    return inScriptBody && candidateScripts.any { it.findScriptBodyVariable(name) != null }
}

private fun ClassNode.findScriptBodyVariable(name: String): Variable? {
    val block = module?.statementBlock
    val fromModule = block?.variableScope?.getDeclaredVariable(name) ?: block?.declaredVariableInBlock(name)
    if (fromModule != null) return fromModule
    val body = methods.firstOrNull { it.declaringClass === this && it.isScriptBody }
    val bodyBlock = body?.code as? BlockStatement
    return body?.variableScope?.getDeclaredVariable(name)
        ?: bodyBlock?.variableScope?.getDeclaredVariable(name)
        ?: bodyBlock?.declaredVariableInBlock(name)
}

private fun scriptClassesOf(model: GroovyAstModel, documentUri: URI): List<ClassNode> =
    model.getAllClassNodes().filter { cls ->
        cls.isScriptSafe() && model.getUri(cls).let { it == null || it == documentUri }
    }
