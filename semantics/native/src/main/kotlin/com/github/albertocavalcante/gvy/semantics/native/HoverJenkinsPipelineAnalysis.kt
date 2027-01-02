// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.api.internal.ast.isScriptSafe
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.DynamicVariable
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.GStringExpression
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
private val STAGE_CONTAINER_BLOCKS = setOf("stages", "parallel", "matrix")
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
 * Infers lightweight argument type hints (`"Map"`, `"String"`, `"Closure"`, `"List"`, `"boolean"`, `"int"`, etc.)
 * for each positional/named argument of [call] so Jenkins `vars/<name>.groovy` overload selection prefers matching
 * parameter types (for example `notifyBuild([urgent: true])` picking `call(Map config)` over `call(String message)`).
 */
fun extractCallArgumentTypeHints(call: MethodCallExpression): List<String?> =
    extractCallArguments(call).map(::inferCallArgumentTypeHint)

private fun inferCallArgumentTypeHint(arg: Expression): String? = when (arg) {
    is MapExpression -> "Map"
    is ListExpression -> "List"
    is ClosureExpression -> "Closure"
    is GStringExpression -> "String"
    is ConstantExpression -> inferConstantTypeHint(arg.value)
    is ConstructorCallExpression -> arg.type.nameWithoutPackage
    else -> arg.type?.takeUnless { ClassHelper.isDynamicTyped(it) }?.nameWithoutPackage
}

private fun inferConstantTypeHint(value: Any?): String? = when (value) {
    is String -> "String"
    is Boolean -> "boolean"
    is Int -> "int"
    is Long -> "long"
    is Double -> "double"
    is Float -> "float"
    is Number -> value.javaClass.simpleName
    else -> null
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
    if (moduleNode == null || !canMatchEnvOrParamNode(node)) return null
    val locator = JenkinsAccessLocator(node)
    locator.visitModule(moduleNode)
    val access = locator.matchedAccess ?: return null
    val sourceLines = lazy(LazyThreadSafetyMode.NONE) { sourceText?.lines() }
    val collector = DeclarativePipelineCollector(access.enclosingPipeline, sourceLines)
    collector.collect(moduleNode)
    return collector.resolveHit(access)
}

private fun canMatchEnvOrParamNode(node: ASTNode): Boolean = when (node) {
    is PropertyExpression -> isUnshadowedJenkinsReceiver(node.objectExpression)
    is BinaryExpression ->
        node.operation.type == Types.LEFT_SQUARE_BRACKET &&
            isUnshadowedJenkinsReceiver(node.leftExpression)
    is ConstantExpression -> (node.value as? String)?.isNotBlank() == true
    else -> false
}

private fun isUnshadowedJenkinsReceiver(expr: Expression): Boolean {
    val variable = expr as? VariableExpression ?: return false
    val accessed = variable.accessedVariable
    return variable.name in ENV_OR_PARAMS && (accessed == null || accessed is DynamicVariable)
}

private data class AccessMatch(
    val receiverName: String,
    val keyName: String,
    val keyNode: ASTNode,
    val enclosingPipeline: ClosureExpression?,
    val enclosingStages: List<ClosureExpression>,
)

private class PipelineDeclarations {
    val pipelineEnvs = LinkedHashMap<String, JenkinsWorkspaceEnvDeclaration>()
    val stageEnvs = LinkedHashMap<ClosureExpression, MutableMap<String, JenkinsWorkspaceEnvDeclaration>>()
    val pipelineParams = LinkedHashMap<String, JenkinsWorkspaceParamDeclaration>()
}

private class JenkinsAccessLocator(private val targetNode: ASTNode) : CodeVisitorSupport() {
    private val pipelineStack = ArrayDeque<ClosureExpression>()
    private val stageStack = ArrayDeque<ClosureExpression>()
    var matchedAccess: AccessMatch? = null
        private set

    fun visitModule(module: ModuleNode) {
        module.statementBlock?.visit(this)
        if (matchedAccess != null) return
        module.methods.orEmpty().forEach(::visitMethodBody)
        if (matchedAccess != null) return
        module.classes.orEmpty()
            .filterNot { it.isScriptSafe() }
            .flatMap { it.methods.orEmpty() }
            .forEach(::visitMethodBody)
    }

    private fun visitMethodBody(method: MethodNode) {
        if (matchedAccess != null) return
        method.parameters?.forEach { it.initialExpression?.visit(this) }
        method.code?.visit(this)
    }

    override fun visitMethodCallExpression(call: MethodCallExpression) {
        if (matchedAccess != null) return
        val bodyClosure = if (call.isImplicitThis) extractTrailingClosure(call) else null
        when {
            call.methodAsString == "pipeline" && bodyClosure != null -> {
                pipelineStack.addLast(bodyClosure)
                super.visitMethodCallExpression(call)
                pipelineStack.removeLast()
            }
            call.methodAsString == "stage" && bodyClosure != null && pipelineStack.isNotEmpty() -> {
                stageStack.addLast(bodyClosure)
                super.visitMethodCallExpression(call)
                stageStack.removeLast()
            }
            else -> super.visitMethodCallExpression(call)
        }
    }

    override fun visitPropertyExpression(expression: PropertyExpression) {
        if (matchedAccess == null && isUnshadowedJenkinsReceiver(expression.objectExpression)) {
            val isTarget = expression === targetNode || expression.property === targetNode
            val receiver = (expression.objectExpression as? VariableExpression)?.name
            val keyName = expression.propertyAsString
            if (isTarget && receiver != null && !keyName.isNullOrBlank()) {
                matchedAccess = AccessMatch(
                    receiverName = receiver,
                    keyName = keyName,
                    keyNode = expression.property,
                    enclosingPipeline = pipelineStack.lastOrNull(),
                    enclosingStages = stageStack.toList(),
                )
                return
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
                matchedAccess = AccessMatch(
                    receiverName = receiver,
                    keyName = keyName,
                    keyNode = keyExpr,
                    enclosingPipeline = pipelineStack.lastOrNull(),
                    enclosingStages = stageStack.toList(),
                )
                return
            }
        }
        super.visitBinaryExpression(expression)
    }
}

private class DeclarativePipelineCollector(
    private val targetPipeline: ClosureExpression?,
    private val sourceLines: Lazy<List<String>?>,
) : CodeVisitorSupport() {
    val declarations = PipelineDeclarations()

    fun collect(module: ModuleNode) {
        if (targetPipeline != null) {
            collectPipelineClosure(targetPipeline)
            return
        }
        module.statementBlock?.visit(this)
        module.methods.orEmpty().forEach { it.code?.visit(this) }
        module.classes.orEmpty()
            .filterNot { it.isScriptSafe() }
            .flatMap { it.methods.orEmpty() }
            .forEach { it.code?.visit(this) }
    }

    override fun visitMethodCallExpression(call: MethodCallExpression) {
        val bodyClosure = if (call.isImplicitThis && call.methodAsString == "pipeline") {
            extractTrailingClosure(call)
        } else {
            null
        }
        if (bodyClosure != null) {
            collectPipelineClosure(bodyClosure)
        } else {
            super.visitMethodCallExpression(call)
        }
    }

    private fun collectPipelineClosure(pipelineClosure: ClosureExpression) {
        for (call in directImplicitBlockCalls(pipelineClosure)) {
            val childClosure = extractTrailingClosure(call) ?: continue
            when (call.methodAsString) {
                "environment" -> collectEnvironmentEntries(childClosure, "pipeline", declarations.pipelineEnvs)
                "parameters" -> collectParameterEntries(childClosure)
                in STAGE_CONTAINER_BLOCKS -> collectStagesContainer(childClosure)
            }
        }
    }

    private fun collectStagesContainer(containerClosure: ClosureExpression) {
        for (call in directImplicitBlockCalls(containerClosure)) {
            val childClosure = extractTrailingClosure(call) ?: continue
            when (call.methodAsString) {
                "stage" -> collectStageClosure(call, childClosure)
                in STAGE_CONTAINER_BLOCKS -> collectStagesContainer(childClosure)
            }
        }
    }

    private fun collectStageClosure(stageCall: MethodCallExpression, stageClosure: ClosureExpression) {
        val stageName = extractFirstStringArg(stageCall)
        val scopeLabel = if (stageName != null) "stage('$stageName')" else "stage"
        for (call in directImplicitBlockCalls(stageClosure)) {
            val childClosure = extractTrailingClosure(call) ?: continue
            when (call.methodAsString) {
                "environment" -> {
                    val bucket = declarations.stageEnvs.getOrPut(stageClosure) { LinkedHashMap() }
                    collectEnvironmentEntries(childClosure, scopeLabel, bucket)
                }
                in STAGE_CONTAINER_BLOCKS -> collectStagesContainer(childClosure)
            }
        }
    }

    private fun collectEnvironmentEntries(
        closure: ClosureExpression,
        scope: String,
        target: MutableMap<String, JenkinsWorkspaceEnvDeclaration>,
    ) {
        val statements = (closure.code as? BlockStatement)?.statements.orEmpty()
        for (stmt in statements) {
            parseEnvironmentEntry(stmt, scope, sourceLines)?.let { entry ->
                target[entry.name] = entry
            }
        }
    }

    private fun collectParameterEntries(closure: ClosureExpression) {
        val statements = (closure.code as? BlockStatement)?.statements.orEmpty()
        for (stmt in statements) {
            val call = (stmt as? ExpressionStatement)?.expression as? MethodCallExpression ?: continue
            parseParameterDeclaration(call)?.let { decl ->
                declarations.pipelineParams[decl.name] = decl
            }
        }
    }

    private fun directImplicitBlockCalls(closure: ClosureExpression): List<MethodCallExpression> {
        val statements = (closure.code as? BlockStatement)?.statements.orEmpty()
        return statements.mapNotNull { stmt ->
            ((stmt as? ExpressionStatement)?.expression as? MethodCallExpression)?.takeIf { it.isImplicitThis }
        }
    }

    fun resolveHit(access: AccessMatch): JenkinsWorkspaceSymbolHit? = when (access.receiverName) {
        "env" -> {
            val resolved = access.enclosingStages.asReversed()
                .firstNotNullOfOrNull { stage -> declarations.stageEnvs[stage]?.get(access.keyName) }
                ?: declarations.pipelineEnvs[access.keyName]
            resolved?.let { JenkinsWorkspaceSymbolHit.Env(it, access.keyNode) }
        }
        "params" -> declarations.pipelineParams[access.keyName]
            ?.let { JenkinsWorkspaceSymbolHit.Param(it, access.keyNode) }
        else -> null
    }
}

private fun parseEnvironmentEntry(
    stmt: Statement,
    scope: String,
    sourceLines: Lazy<List<String>?>,
): JenkinsWorkspaceEnvDeclaration? {
    val assign = (stmt as? ExpressionStatement)?.expression as? BinaryExpression ?: return null
    if (assign.operation.type != Types.ASSIGN) return null
    val varExpr = assign.leftExpression as? VariableExpression ?: return null
    val (displayValue, isCredentials) = formatEnvRightHandSide(assign.rightExpression, sourceLines)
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

private fun formatEnvRightHandSide(expr: Expression, sourceLines: Lazy<List<String>?>): Pair<String, Boolean> {
    if (expr is MethodCallExpression && expr.methodAsString == "credentials") {
        val credId = extractFirstStringArg(expr)
        val rendered = if (credId != null) "credentials('$credId')" else "credentials(...)"
        return rendered to true
    }
    val literal = formatSimpleLiteral(expr)
    if (literal != null) return literal to false
    val raw = extractSourceSlice(sourceLines.value, expr) ?: expr.text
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

private fun extractSourceSlice(sourceLines: List<String>?, node: ASTNode): String? {
    if (sourceLines == null || node.lineNumber < 1 || node.columnNumber < 1) return null
    if (node.lastLineNumber != node.lineNumber || node.lastColumnNumber < node.columnNumber) return null
    val line = sourceLines.getOrNull(node.lineNumber - 1) ?: return null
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
