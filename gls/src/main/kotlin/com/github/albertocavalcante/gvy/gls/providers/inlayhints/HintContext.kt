// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.inlayhints

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.SymbolTable
import com.github.albertocavalcante.groovyparser.ast.symbols.Symbol
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.InlayHintsConfiguration
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import io.github.oshai.kotlinlogging.KLogger
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Variable
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.codehaus.groovy.syntax.Types

/**
 * Context for processing AST nodes during inlay hint generation.
 *
 * This class encapsulates all the dependencies and configuration needed
 * by hint strategies to generate inlay hints.
 *
 * @property astModel The AST model for the current file
 * @property moduleNode The module node for the current file (may be null)
 * @property symbolTable The symbol table for the current file (may be null)
 * @property workspaceSymbols All symbols from the workspace
 * @property compilationService The compilation service for resolving types
 * @property semanticResolver The semantic type resolver
 * @property config The inlay hints configuration
 * @property logger The logger for diagnostic messages
 */
data class HintContext(
    val astModel: GroovyAstModel,
    val moduleNode: ModuleNode?,
    val symbolTable: SymbolTable?,
    val workspaceSymbols: List<Symbol>,
    val compilationService: GroovyCompilationService,
    val semanticResolver: SemanticTypeResolver,
    val config: InlayHintsConfiguration,
    val logger: KLogger,
) {
    /**
     * [workspaceSymbols]' methods keyed by method name and owner simple name, built once per request on
     * first use. Each call then reads only the methods it could match instead of re-scanning every
     * workspace symbol (#1312); common names such as `get` stay cheap because the owner narrows them.
     */
    val workspaceMethods: Map<WorkspaceMethodKey, List<Symbol.Method>> by lazy {
        workspaceSymbols.asSequence().filterIsInstance<Symbol.Method>()
            .mapNotNull { method ->
                method.owner?.let { WorkspaceMethodKey(method.name, it.nameWithoutPackage) to method }
            }
            .groupBy({ it.first }, { it.second })
    }

    /**
     * Local variables assigned anywhere after their declaration, including inside closures that capture
     * them, built once per request on first use. Their declared initializer no longer tells the type.
     */
    private val assignments: Map<Variable, List<BinaryExpression>> by lazy {
        astModel.getAllNodes().asSequence()
            .filterIsInstance<BinaryExpression>()
            .filter { it !is DeclarationExpression && Types.isAssignment(it.operation.type) }
            .flatMap { assignment ->
                // `(u, v) = [...]` assigns every variable of the tuple on the left.
                val targets = when (val left = assignment.leftExpression) {
                    is TupleExpression -> left.expressions.asSequence()
                    else -> sequenceOf(left)
                }
                targets.mapNotNull { (it as? VariableExpression)?.accessedVariable }
                    .map { variable -> variable to assignment }
            }
            .groupBy({ it.first }, { it.second })
    }

    /** Only trust source order for direct statements in the same method body, never across a closure or loop. */
    fun mayBeReassigned(variable: Variable, call: MethodCallExpression): Boolean {
        val writes = assignments[variable] ?: return false
        val statement = astModel.getParent(call) as? ExpressionStatement
        val block = statement?.let { astModel.getParent(it) } as? BlockStatement
        if (block == null || astModel.getParent(block) !is MethodNode) return true
        return writes.any { write ->
            val parent = astModel.getParent(write) as? ExpressionStatement
            parent == null || astModel.getParent(parent) !== block || !write.isAfter(call)
        }
    }

    private fun BinaryExpression.isAfter(call: MethodCallExpression): Boolean = call.lastLineNumber > 0 && (
        lineNumber > call.lastLineNumber ||
            (lineNumber == call.lastLineNumber && call.lastColumnNumber > 0 && columnNumber >= call.lastColumnNumber)
        )

    /**
     * Whether [typeName] is a full class name to match exactly (#1374). A qualified name always is. A bare
     * name is the full name of a default-package class, but only default-package code can use one, so in
     * packaged (or unknown) code a bare name stays a simple name.
     */
    fun namesExactly(typeName: String): Boolean =
        typeName.contains('.') || (moduleNode != null && moduleNode.packageName.isNullOrBlank())
}

/** A workspace method lookup key: the method's name and its declaring class's simple name. */
data class WorkspaceMethodKey(val name: String, val ownerSimpleName: String)
