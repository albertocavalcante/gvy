// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.DynamicVariable
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.codehaus.groovy.ast.stmt.Statement
import org.codehaus.groovy.syntax.Types

private const val MAX_VALUE_DISPLAY_LENGTH = 52
private const val ELLIPSIS_LENGTH = 3
private val ENV_OR_PARAMS = setOf("env", "params")
private val SECRET_PARAM_KINDS = setOf("password", "credentials")
private val WHITESPACE_RUN_REGEX = Regex("\\s+")

/** Workspace-declared Jenkins `environment { KEY = ... }` binding. */
data class JenkinsWorkspaceEnvDeclaration(
    val name: String,
    val displayValue: String,
    val scope: String,
    val isCredentials: Boolean,
)

/** Workspace-declared Jenkins `parameters { string/booleanParam/choice/text/password(...) }` entry. */
data class JenkinsWorkspaceParamDeclaration(
    val name: String,
    val paramKind: String,
    val displayType: String,
    val defaultValue: String? = null,
    val choices: List<String> = emptyList(),
    val description: String? = null,
    val isSecret: Boolean = false,
)

/** Resolved workspace Jenkins `env` or `params` reference alongside the tight key AST node for hover range. */
sealed interface JenkinsWorkspaceSymbolHit {
    val keyNode: ASTNode

    data class Env(val declaration: JenkinsWorkspaceEnvDeclaration, override val keyNode: ASTNode) :
        JenkinsWorkspaceSymbolHit

    data class Param(val declaration: JenkinsWorkspaceParamDeclaration, override val keyNode: ASTNode) :
        JenkinsWorkspaceSymbolHit
}

/**
 * Returns true if [node] is a property (`env.KEY`, `params.KEY`) or subscript (`env['KEY']`, `params['KEY']`)
 * access on an unshadowed Jenkins `env` or `params` global variable.
 */
fun isJenkinsEnvOrParamAccessNode(node: ASTNode): Boolean = when (node) {
    is PropertyExpression -> isUnshadowedJenkinsReceiver(node.objectExpression)
    is BinaryExpression ->
        node.operation.type == Types.LEFT_SQUARE_BRACKET &&
            isUnshadowedJenkinsReceiver(node.leftExpression)
    else -> false
}

/**
 * Resolves a hover on `env.KEY`, `env['KEY']`, `params.KEY`, or `params['KEY']` against workspace-declared
 * `pipeline { environment { ... } }`, `stage('...') { environment { ... } }`, and `pipeline { parameters { ... } }`.
 */
fun resolveJenkinsWorkspaceEnvOrParam(
    node: ASTNode,
    moduleNode: ModuleNode?,
    sourceText: String? = null,
): JenkinsWorkspaceSymbolHit? {
    if (moduleNode == null) return null
    val inspector = JenkinsPipelineInspector(node, sourceText)
    inspector.visitModule(moduleNode)
    return inspector.resolve()
}

private fun isUnshadowedJenkinsReceiver(expr: Expression): Boolean {
    val variable = expr as? VariableExpression ?: return false
    return variable.name in ENV_OR_PARAMS && variable.accessedVariable is DynamicVariable
}

private data class AccessMatch(
    val receiverName: String,
    val keyName: String,
    val keyNode: ASTNode,
    val enclosingStages: List<ClosureExpression>,
)

private class JenkinsPipelineInspector(private val targetNode: ASTNode, private val sourceText: String?) :
    CodeVisitorSupport() {
    private val pipelineEnvs = LinkedHashMap<String, JenkinsWorkspaceEnvDeclaration>()
    private val stageEnvs = LinkedHashMap<ClosureExpression, MutableMap<String, JenkinsWorkspaceEnvDeclaration>>()
    private val pipelineParams = LinkedHashMap<String, JenkinsWorkspaceParamDeclaration>()
    private val stageStack = ArrayDeque<ClosureExpression>()
    private var matchedAccess: AccessMatch? = null

    fun visitModule(module: ModuleNode) {
        module.statementBlock?.visit(this)
        module.methods.orEmpty().forEach(::visitMethodBody)
        module.classes.orEmpty()
            .filterNot { it.isScript }
            .flatMap { it.methods.orEmpty() }
            .forEach(::visitMethodBody)
    }

    private fun visitMethodBody(method: MethodNode) {
        method.parameters?.forEach { it.initialExpression?.visit(this) }
        method.code?.visit(this)
    }

    fun resolve(): JenkinsWorkspaceSymbolHit? {
        val access = matchedAccess ?: return null
        return when (access.receiverName) {
            "env" -> resolveEnv(access)?.let { JenkinsWorkspaceSymbolHit.Env(it, access.keyNode) }
            "params" -> pipelineParams[access.keyName]?.let { JenkinsWorkspaceSymbolHit.Param(it, access.keyNode) }
            else -> null
        }
    }

    private fun resolveEnv(access: AccessMatch): JenkinsWorkspaceEnvDeclaration? {
        for (stageClosure in access.enclosingStages.asReversed()) {
            stageEnvs[stageClosure]?.get(access.keyName)?.let { return it }
        }
        return pipelineEnvs[access.keyName]
    }

    override fun visitMethodCallExpression(call: MethodCallExpression) {
        val name = call.methodAsString
        val bodyClosure = extractTrailingClosure(call)
        when {
            name == "stage" && bodyClosure != null -> visitStageCall(call, bodyClosure)
            name == "environment" && bodyClosure != null -> visitEnvironmentCall(bodyClosure)
            name == "parameters" && bodyClosure != null -> visitParametersCall(bodyClosure)
            else -> super.visitMethodCallExpression(call)
        }
    }

    private fun visitStageCall(call: MethodCallExpression, bodyClosure: ClosureExpression) {
        val stageName = extractFirstStringArg(call)
        stageStack.addLast(bodyClosure)
        val bodyStatements = (bodyClosure.code as? BlockStatement)?.statements.orEmpty()
        for (stmt in bodyStatements) {
            val childCall = (stmt as? ExpressionStatement)?.expression as? MethodCallExpression
            val childClosure = childCall?.let(::extractTrailingClosure)
            if (childCall?.methodAsString == "environment" && childClosure != null) {
                val scopeLabel = if (stageName != null) "stage('$stageName')" else "stage"
                val bucket = stageEnvs.getOrPut(bodyClosure) { LinkedHashMap() }
                collectEnvironmentEntries(childClosure, scopeLabel, bucket)
            }
        }
        super.visitMethodCallExpression(call)
        stageStack.removeLast()
    }

    private fun visitEnvironmentCall(bodyClosure: ClosureExpression) {
        if (stageStack.isEmpty()) {
            collectEnvironmentEntries(bodyClosure, "pipeline", pipelineEnvs)
        }
        bodyClosure.code?.visit(this)
    }

    private fun visitParametersCall(bodyClosure: ClosureExpression) {
        collectParameterEntries(bodyClosure)
        bodyClosure.code?.visit(this)
    }

    override fun visitPropertyExpression(expression: PropertyExpression) {
        if (matchedAccess == null && isUnshadowedJenkinsReceiver(expression.objectExpression)) {
            val isTarget = expression === targetNode || expression.property === targetNode
            val receiver = (expression.objectExpression as? VariableExpression)?.name
            val keyName = expression.propertyAsString
            if (isTarget && receiver != null && !keyName.isNullOrBlank()) {
                matchedAccess = AccessMatch(receiver, keyName, expression.property, stageStack.toList())
            }
        }
        super.visitPropertyExpression(expression)
    }

    override fun visitBinaryExpression(expression: BinaryExpression) {
        val keyExpr = expression.rightExpression as? ConstantExpression
        val isSubscript = matchedAccess == null &&
            expression.operation.type == Types.LEFT_SQUARE_BRACKET &&
            isUnshadowedJenkinsReceiver(expression.leftExpression)
        if (isSubscript && keyExpr != null) {
            val keyName = (keyExpr.value as? String)?.takeIf { it.isNotBlank() }
            val receiver = (expression.leftExpression as? VariableExpression)?.name
            val isTarget = expression === targetNode || keyExpr === targetNode
            if (isTarget && receiver != null && keyName != null) {
                matchedAccess = AccessMatch(receiver, keyName, keyExpr, stageStack.toList())
            }
        }
        super.visitBinaryExpression(expression)
    }

    private fun collectEnvironmentEntries(
        closure: ClosureExpression,
        scope: String,
        target: MutableMap<String, JenkinsWorkspaceEnvDeclaration>,
    ) {
        val statements = (closure.code as? BlockStatement)?.statements.orEmpty()
        for (stmt in statements) {
            parseEnvironmentEntry(stmt, scope, sourceText)?.let { entry ->
                target[entry.name] = entry
            }
        }
    }

    private fun collectParameterEntries(closure: ClosureExpression) {
        val statements = (closure.code as? BlockStatement)?.statements.orEmpty()
        for (stmt in statements) {
            val call = (stmt as? ExpressionStatement)?.expression as? MethodCallExpression ?: continue
            parseParameterDeclaration(call)?.let { decl ->
                pipelineParams[decl.name] = decl
            }
        }
    }
}

private fun parseEnvironmentEntry(
    stmt: Statement,
    scope: String,
    sourceText: String?,
): JenkinsWorkspaceEnvDeclaration? {
    val assign = (stmt as? ExpressionStatement)?.expression as? BinaryExpression ?: return null
    if (assign.operation.type != Types.ASSIGN) return null
    val varExpr = assign.leftExpression as? VariableExpression ?: return null
    val (displayValue, isCredentials) = formatEnvRightHandSide(assign.rightExpression, sourceText)
    return JenkinsWorkspaceEnvDeclaration(
        name = varExpr.name,
        displayValue = displayValue,
        scope = scope,
        isCredentials = isCredentials,
    )
}

private fun parseParameterDeclaration(call: MethodCallExpression): JenkinsWorkspaceParamDeclaration? {
    val paramKind = call.methodAsString ?: return null
    val namedArgs = extractNamedArgumentMap(call) ?: return null
    val name = ((namedArgs["name"] as? ConstantExpression)?.value as? String)
        ?.takeIf { it.isNotBlank() } ?: return null
    val description = ((namedArgs["description"] as? ConstantExpression)?.value as? String)
        ?.takeIf { it.isNotBlank() }
    val choices = extractChoices(namedArgs["choices"])
    val isSecret = paramKind in SECRET_PARAM_KINDS
    val defaultValue = when {
        isSecret -> null
        namedArgs["defaultValue"] != null -> formatSimpleLiteral(namedArgs["defaultValue"])
        paramKind == "choice" && choices.isNotEmpty() -> "'${choices.first()}'"
        else -> null
    }
    return JenkinsWorkspaceParamDeclaration(
        name = name,
        paramKind = paramKind,
        displayType = jenkinsParamDisplayType(paramKind),
        defaultValue = defaultValue,
        choices = choices,
        description = description,
        isSecret = isSecret,
    )
}

private fun jenkinsParamDisplayType(paramKind: String): String = when (paramKind) {
    "string", "text", "choice" -> "String"
    "booleanParam" -> "boolean"
    "password" -> "Secret"
    "file", "base64File" -> "File"
    "credentials" -> "Credentials"
    else -> "Object"
}

private fun formatEnvRightHandSide(expr: Expression, sourceText: String?): Pair<String, Boolean> {
    if (expr is MethodCallExpression && expr.methodAsString == "credentials") {
        val credId = extractFirstStringArg(expr)
        val rendered = if (credId != null) "credentials('$credId')" else "credentials(...)"
        return rendered to true
    }
    val literal = formatSimpleLiteral(expr)
    if (literal != null) return literal to false
    val raw = extractSourceSlice(sourceText, expr) ?: expr.text
    val singleLine = raw.replace(WHITESPACE_RUN_REGEX, " ").trim()
    val bounded = if (singleLine.length > MAX_VALUE_DISPLAY_LENGTH) {
        singleLine.take(MAX_VALUE_DISPLAY_LENGTH - ELLIPSIS_LENGTH) + "..."
    } else {
        singleLine
    }
    return bounded to false
}

private fun formatSimpleLiteral(expr: Expression?): String? {
    val constant = expr as? ConstantExpression ?: return null
    return when (val v = constant.value) {
        null -> "null"
        is String -> "'${v.replace("'", "\\'")}'"
        else -> v.toString()
    }
}

private fun extractChoices(expr: Expression?): List<String> = when (expr) {
    is ListExpression -> expr.expressions.mapNotNull { (it as? ConstantExpression)?.value?.toString() }
    is ConstantExpression -> (expr.value as? String)?.lines()?.filter { it.isNotBlank() }.orEmpty()
    else -> emptyList()
}

private fun extractNamedArgumentMap(call: MethodCallExpression): Map<String, Expression>? {
    val mapExpr = when (val args = call.arguments) {
        is MapExpression -> args
        is TupleExpression -> args.expressions.filterIsInstance<MapExpression>().firstOrNull()
        else -> null
    } ?: return null
    return buildMap {
        for (entry in mapExpr.mapEntryExpressions) {
            val key = (entry.keyExpression as? ConstantExpression)?.value as? String ?: continue
            put(key, entry.valueExpression)
        }
    }
}

private fun extractTrailingClosure(call: MethodCallExpression): ClosureExpression? {
    val args = when (val raw = call.arguments) {
        is TupleExpression -> raw.expressions.orEmpty()
        else -> listOf(raw)
    }
    return args.lastOrNull() as? ClosureExpression
}

private fun extractFirstStringArg(call: MethodCallExpression): String? {
    val args = when (val raw = call.arguments) {
        is TupleExpression -> raw.expressions.orEmpty()
        else -> listOf(raw)
    }
    return (args.firstOrNull() as? ConstantExpression)?.value as? String
}

private fun extractSourceSlice(sourceText: String?, node: ASTNode): String? {
    if (sourceText == null || node.lineNumber < 1 || node.columnNumber < 1) return null
    if (node.lastLineNumber != node.lineNumber || node.lastColumnNumber < node.columnNumber) return null
    val line = sourceText.lines().getOrNull(node.lineNumber - 1) ?: return null
    val startCol = codePointColumnToUtf16Offset(line, node.columnNumber)
    val utf16SpanEnd = (startCol + (node.lastColumnNumber - node.columnNumber)).coerceIn(startCol, line.length)
    val cpEnd = codePointColumnToUtf16Offset(line, node.lastColumnNumber).coerceAtLeast(startCol)
    val quote = line.getOrNull(startCol)?.takeIf { it == '\'' || it == '"' }
    val endCol = if (quote != null && utf16SpanEnd > startCol + 1 && line[utf16SpanEnd - 1] == quote) {
        utf16SpanEnd
    } else {
        cpEnd
    }
    return line.substring(startCol, endCol)
}

private fun codePointColumnToUtf16Offset(line: String, col1Based: Int): Int {
    val targetCodePoints = (col1Based - 1).coerceAtLeast(0)
    var offset = 0
    var count = 0
    while (offset < line.length && count < targetCodePoints) {
        offset += Character.charCount(line.codePointAt(offset))
        count++
    }
    return offset
}
