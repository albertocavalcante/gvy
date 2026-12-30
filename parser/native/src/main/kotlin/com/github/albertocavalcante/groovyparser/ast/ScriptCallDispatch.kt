// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.DynamicVariable
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.Variable
import org.codehaus.groovy.ast.expr.BinaryExpression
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
import org.codehaus.groovy.ast.stmt.ForStatement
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
    val shadowedByMember = candidateScripts.any { it.declaresCallableMember(methodName) }
    val shadowedByLocal = call.isImplicitThis && (
        ancestors.any { it.declaresLexicalVariableBefore(methodName, call) } ||
            isShadowedByScriptBodyLocal(enclosingMethod, candidateScripts, methodName, call)
        )
    return if (shadowedByMember || shadowedByLocal) ScriptCallDispatch.OTHER else ScriptCallDispatch.SCRIPT_THIS
}

private fun VariableExpression.isDynamicallyTypedReceiver(astModel: GroovyAstModel?, uri: URI): Boolean {
    val variable: Variable = accessedVariable ?: findVisibleVariable(this, astModel, uri) ?: this
    val dynamicallyTyped = variable is DynamicVariable ||
        variable.isDynamicTyped ||
        variable.originType.name in DYNAMIC_RECEIVER_TYPES
    return dynamicallyTyped && !(variable is VariableExpression && variable.hasConcreteInitializer(astModel, this, uri))
}

private fun findVisibleVariable(expr: VariableExpression, astModel: GroovyAstModel?, uri: URI): Variable? {
    if (astModel == null) return null
    val ancestors = generateSequence(astModel.getParent(expr)) { astModel.getParent(it) }.toList()
    return ancestors.firstNotNullOfOrNull { it.declaredVariableInScopeBefore(expr.name, expr) }
        ?: findScriptBodyVariableIfVisible(ancestors, expr.name, expr, astModel, uri)
}

private fun findScriptBodyVariableIfVisible(
    ancestors: List<ASTNode>,
    name: String,
    site: ASTNode,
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
    return moduleBlock?.declaredVariableInBlockBefore(name, site)
        ?: scripts.firstNotNullOfOrNull { it.findScriptBodyVariableBefore(name, site) }
}

private fun ASTNode.declaredVariableInScopeBefore(name: String, site: ASTNode): Variable? = when (this) {
    is BlockStatement -> declaredVariableInBlockBefore(name, site)
    is ClosureExpression -> parameters?.firstOrNull { it.name == name }
    is ForStatement -> variable?.takeIf { it.name == name }
    is MethodNode ->
        parameters.firstOrNull { it.name == name }
            ?: (code as? BlockStatement)?.declaredVariableInBlockBefore(name, site)
    is ClassNode -> getDeclaredField(name) ?: getProperty(name)
    else -> null
}

private fun BlockStatement.declaredVariableInBlockBefore(name: String, site: ASTNode): VariableExpression? =
    statements.firstNotNullOfOrNull { stmt ->
        val decl = (stmt as? ExpressionStatement)?.expression as? DeclarationExpression
        decl?.takeIf { it.endsBefore(site) }?.declaredVariableNamed(name)
    }

private fun Expression.declaredVariableNamed(name: String): VariableExpression? {
    val declaration = this as? DeclarationExpression ?: return null
    return when (val left = declaration.leftExpression) {
        is VariableExpression -> left.takeIf { it.name == name }
        is TupleExpression ->
            left.expressions.filterIsInstance<VariableExpression>().firstOrNull { it.name == name }
        else -> null
    }
}

private fun VariableExpression.hasConcreteInitializer(
    astModel: GroovyAstModel?,
    reference: ASTNode,
    uri: URI,
): Boolean {
    val declaration = astModel?.getParent(this) as? DeclarationExpression ?: return false
    if (declaration.leftExpression !== this) return false
    val concrete = when (val initializer = declaration.rightExpression) {
        is ConstructorCallExpression, is MapExpression, is ListExpression, is GStringExpression -> true
        is ConstantExpression -> initializer.value != null
        else -> false
    }
    return concrete && !isReassignedBefore(this, declaration, reference, astModel, uri)
}

private fun isReassignedBefore(
    target: VariableExpression,
    declaration: DeclarationExpression,
    site: ASTNode,
    astModel: GroovyAstModel,
    uri: URI,
): Boolean {
    val scope = generateSequence(astModel.getParent(declaration)) { astModel.getParent(it) }
        .firstOrNull { it is BlockStatement || it is MethodNode || it is ClosureExpression || it is ModuleNode }
    var reassigned = false
    val visitor = object : CodeVisitorSupport() {
        override fun visitBinaryExpression(expression: BinaryExpression) {
            val isAssign = !reassigned && expression !is DeclarationExpression && expression.operation.text == "="
            val lhs = if (isAssign) expression.leftExpression as? VariableExpression else null
            val sameVar = lhs != null && (lhs.accessedVariable === target || lhs.name == target.name)
            if (sameVar && declaration.endsBefore(expression) && expression.endsBefore(site)) {
                reassigned = true
            }
            super.visitBinaryExpression(expression)
        }
    }
    when (scope) {
        is BlockStatement -> scope.visit(visitor)
        is ClosureExpression -> scope.code?.visit(visitor)
        is MethodNode -> scope.code?.visit(visitor)
        is ModuleNode -> scope.statementBlock?.visit(visitor)
        else -> scriptClassesOf(astModel, uri).forEach { it.module?.statementBlock?.visit(visitor) }
    }
    return reassigned
}

private fun ASTNode.endsBefore(other: ASTNode): Boolean {
    if (lastLineNumber <= 0 || other.lineNumber <= 0) return false
    return lastLineNumber < other.lineNumber ||
        (lastLineNumber == other.lineNumber && lastColumnNumber <= other.columnNumber)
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

private fun ASTNode.declaresLexicalVariableBefore(name: String, site: ASTNode): Boolean = when (this) {
    is ClosureExpression -> parameters?.any { it.name == name } == true
    is ForStatement -> variable?.name == name
    is BlockStatement -> declaredVariableInBlockBefore(name, site) != null
    is MethodNode -> parameters.any { it.name == name }
    else -> false
}

private fun isShadowedByScriptBodyLocal(
    enclosingMethod: MethodNode?,
    candidateScripts: List<ClassNode>,
    name: String,
    site: ASTNode,
): Boolean {
    val inScriptBody = enclosingMethod == null || enclosingMethod.isScriptBody
    return inScriptBody && candidateScripts.any { it.findScriptBodyVariableBefore(name, site) != null }
}

private fun ClassNode.findScriptBodyVariableBefore(name: String, site: ASTNode): Variable? {
    val fromModule = module?.statementBlock?.declaredVariableInBlockBefore(name, site)
    if (fromModule != null) return fromModule
    val body = methods.firstOrNull { it.declaringClass === this && it.isScriptBody }
    val bodyBlock = body?.code as? BlockStatement
    return bodyBlock?.declaredVariableInBlockBefore(name, site)
}

private fun scriptClassesOf(model: GroovyAstModel, documentUri: URI): List<ClassNode> =
    model.getAllClassNodes().filter { cls ->
        cls.isScriptSafe() && model.getUri(cls).let { it == null || it == documentUri }
    }
