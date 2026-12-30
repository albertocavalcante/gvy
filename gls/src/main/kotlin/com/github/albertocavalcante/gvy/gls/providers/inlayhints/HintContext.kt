// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.inlayhints

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.SymbolTable
import com.github.albertocavalcante.groovyparser.ast.symbols.Symbol
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.InlayHintsConfiguration
import com.github.albertocavalcante.gvy.gls.providers.LocalAssignments
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.gvy.semantics.QualifiedClassName
import com.github.albertocavalcante.gvy.semantics.db.SourceMethods
import io.github.oshai.kotlinlogging.KLogger
import org.codehaus.groovy.ast.ModuleNode
import org.eclipse.lsp4j.Position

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
    internal val workspaceSymbolsProvider: (() -> List<Symbol>)? = null,
    internal val workspaceClassLookup: ((String) -> List<Symbol.Class>)? = null,
    internal val sourceText: String? = null,
) {
    private val textIndex: TextIndex? by lazy(LazyThreadSafetyMode.NONE) {
        sourceText?.let(::TextIndex)
    }

    /** Projects a 0-based Groovy code-point [position] to UTF-16 protocol coordinates when source text is available. */
    internal fun toProtocolPosition(position: Position): Position = textIndex?.utf16Position(position) ?: position

    /** Resolve workspace classes on demand when indexed, or group once per request for direct callers (#1312). */
    internal val sourceMethods by lazy {
        val lookup = workspaceClassLookup
        if (lookup != null) {
            SourceMethods(astModel.getAllClassNodes(), javaLangTypeAliases) { simpleName ->
                lookup(simpleName).map { it.node }
            }
        } else {
            val symbols = workspaceSymbolsProvider?.invoke() ?: workspaceSymbols
            SourceMethods(
                astModel.getAllClassNodes(),
                symbols.filterIsInstance<Symbol.Class>().map { it.node },
                javaLangTypeAliases,
            )
        }
    }

    internal fun findSourceMethodCandidates(
        methodName: String,
        argCount: Int,
        receiverType: QualifiedClassName,
        isStaticCall: Boolean,
        source: SourceMethods = sourceMethods,
    ): List<CallableSignature> = source
        .find(receiverType, namesExactly(receiverType.value), methodName)
        .filter { it.parameterNames.size == argCount && (!isStaticCall || it.isStatic) }
        .map { CallableSignature(it.parameterNames, it.parameterTypes) }

    internal val localAssignments: LocalAssignments by lazy(LazyThreadSafetyMode.NONE) {
        LocalAssignments(astModel)
    }

    /**
     * Whether [typeName] is a full class name to match exactly (#1374). A qualified name always is. A bare
     * name is the full name of a default-package class, but only default-package code can use one, so in
     * packaged (or unknown) code a bare name stays a simple name.
     */
    fun namesExactly(typeName: String): Boolean =
        typeName.contains('.') || (moduleNode != null && moduleNode.packageName.isNullOrBlank())
}
