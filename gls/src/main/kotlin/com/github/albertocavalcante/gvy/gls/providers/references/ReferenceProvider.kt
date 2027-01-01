// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.references

import com.github.albertocavalcante.groovyparser.api.internal.ast.isTypedByTypeParameter
import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.isStaticMethodCall
import com.github.albertocavalcante.groovyparser.ast.resolveToDefinition
import com.github.albertocavalcante.gvy.gls.compilation.CompiledDocumentSnapshot
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.converters.toGroovyPosition
import com.github.albertocavalcante.gvy.gls.converters.toLspLocation
import com.github.albertocavalcante.gvy.gls.converters.toLspRange
import com.github.albertocavalcante.gvy.gls.errors.GroovyLspException
import com.github.albertocavalcante.gvy.gls.errors.ReferenceScanFailedException
import com.github.albertocavalcante.gvy.gls.errors.ReferenceScanPhase
import com.github.albertocavalcante.gvy.gls.indexing.WorkspaceSymbolIndex
import com.github.albertocavalcante.gvy.gls.utils.DeclarationRanges
import com.github.albertocavalcante.gvy.gls.utils.ParameterOrigins
import com.github.albertocavalcante.gvy.gls.utils.ParameterSourceRanges
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.gvy.gls.utils.declaredName
import com.github.albertocavalcante.gvy.gls.utils.firstNameOccurrence
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import com.github.albertocavalcante.gvy.gls.utils.staticMethodCallSelectorRange
import com.github.albertocavalcante.gvy.semantics.db.OccurrenceRole
import com.github.albertocavalcante.gvy.semantics.db.SymbolInfo
import com.github.albertocavalcante.gvy.semantics.db.SymbolKind
import com.github.albertocavalcante.gvy.semantics.db.SymbolOccurrence
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.ImportNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.Variable
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import java.net.URI
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Provider for finding references to symbols in Groovy code.
 *
 * Supports both same-file (AST-based) and workspace-wide (SemanticDB-based) reference finding.
 * When a [WorkspaceSymbolIndex] is provided, searches across all files in the workspace.
 * Falls back to same-file AST analysis when workspace index is unavailable.
 *
 * @property compilationService Service for accessing compiled AST and symbol tables
 * @property workspaceSymbolIndex Optional workspace-wide symbol index for cross-file references
 */
class ReferenceProvider(
    private val compilationService: GroovyCompilationService,
    private val workspaceSymbolIndex: WorkspaceSymbolIndex? = null,
) {
    private val logger = KotlinLogging.logger {}

    /**
     * Find all references to the symbol at the given position.
     *
     * Searches both same-file (using AST) and workspace-wide (using SemanticDB) if available.
     * Results are deduplicated to avoid returning the same location twice.
     *
     * @param uri The URI of the document
     * @param position The position in the document
     * @param includeDeclaration Whether to include the declaration in the results
     * @return Flow of locations where the symbol is referenced. The flow fails with
     * [ReferenceScanFailedException] when a scan phase fails, never completing with a partial list.
     */
    fun provideReferences(uri: String, position: Position, includeDeclaration: Boolean): Flow<Location> = channelFlow {
        logger.debug { "Finding references for $uri at ${position.line}:${position.character}" }

        val emittedLocations = mutableSetOf<String>()
        var symbolName: String? = null
        var isLocal = false
        var isTypeParameterTarget = false

        // First, try same-file AST-based reference finding
        scanning(logger, ReferenceScanPhase.DOCUMENT) {
            // A caret inside a declaration but off its name means nothing, in the document and in the index alike.
            // Capture the snapshot, text index, and cursor node once so the guard and scan observe the same compile.
            val context = when (val lookup = lookupReferenceContext(uri, position)) {
                CursorLookup.OffDeclarationName -> return@channelFlow
                CursorLookup.None -> null
                is CursorLookup.Found -> lookup.context
            }
            if (context != null) {
                val definition = resolveTargetDefinition(context)
                isTypeParameterTarget = isTypeParameterReference(context.targetNode, definition)
                // A placeholder redirects to its bound, and its omitted index occurrence can expose an enclosing
                // method instead. Neither scan can answer a type-parameter request as a request for that symbol.
                if (isTypeParameterTarget) return@scanning
                symbolName = definition?.declaredName()
                // Locals and parameters never cross files, and the index gives every local of a
                // class one symbol id (shared with a same-named field), so it must not be searched.
                isLocal = definition is VariableExpression || definition is Parameter
                if (definition != null) {
                    logger.debug { "Found definition via AST: ${definition.javaClass.simpleName}" }
                    findReferences(
                        definition,
                        context.visitor,
                        context.symbolTable,
                        includeDeclaration,
                        ReferenceScanState(
                            emittedLocations,
                            capturedSources = mapOf(context.documentUri to context.source),
                            parameterOrigins = context.parameterOrigins,
                            typeAliases = context.compiled.parseResult.ast?.imports.orEmpty()
                                .filter {
                                    definition is ClassNode &&
                                        it.type?.redirect()?.name == definition.redirect().name
                                }
                                .mapNotNullTo(mutableSetOf()) { it.alias },
                        ),
                    )
                }
            }
        }

        // Second, search workspace-wide using SemanticDB
        workspaceSymbolIndex?.takeUnless { isLocal || isTypeParameterTarget }?.let { index ->
            scanning(logger, ReferenceScanPhase.WORKSPACE) {
                findWorkspaceReferences(
                    WorkspaceReferenceQuery(uri, position, includeDeclaration, symbolName),
                    index,
                    emittedLocations,
                )
            }
        }
    }

    /** Rename must reuse its definition's parse result and propagate scan failures without partial edits. */
    internal fun provideRenameReferences(
        uri: URI,
        definition: ASTNode,
        compiled: CompiledDocumentSnapshot,
        parameterOrigins: ParameterOrigins,
    ): Flow<Location> = channelFlow {
        val source = TextIndex(compiled.sourceText)
        if (definition is ClassNode) {
            val module = checkNotNull(compiled.parseResult.ast) { "No captured type import bindings for rename" }
            check(!module.hasExplicitTypeAlias(definition, source)) {
                "Cannot safely rename through an explicit import alias"
            }
        }
        findReferences(
            definition,
            compiled.parseResult.astModel,
            compiled.parseResult.symbolTable,
            includeDeclaration = true,
            state = ReferenceScanState(
                mutableSetOf(),
                capturedSources = mapOf(uri to source),
                parameterOrigins = parameterOrigins,
                strict = true,
            ),
        )
    }

    private data class WorkspaceReferenceQuery(
        val uri: String,
        val position: Position,
        val includeDeclaration: Boolean,
        val symbolName: String?,
    )

    /**
     * Find references across the workspace using the SemanticDB index.
     *
     * @param query Document URI, cursor position, and reference lookup options
     * @param index The workspace symbol index
     * @param emittedLocations Set of already emitted location keys for deduplication
     */
    private suspend fun ProducerScope<Location>.findWorkspaceReferences(
        query: WorkspaceReferenceQuery,
        index: WorkspaceSymbolIndex,
        emittedLocations: MutableSet<String>,
    ) {
        val uri = query.uri
        val position = query.position
        // Get SemanticDocument for current file
        val origin = index.getDocumentSnapshot(URI.create(uri))
        val originText = origin?.sourceText?.let(::TextIndex)
        val cursor = originText?.codePointPosition(position)
        // These tokens name a type parameter, whose class occurrence is intentionally absent from the index.
        // Do not select a containing method or class declaration in its place.
        if (origin == null ||
            cursor == null ||
            origin.document.typeParameterUses.any { it.contains(cursor.line, cursor.character) }
        ) {
            logger.debug { "No indexed target found for $uri at ${position.line}:${position.character}" }
            return
        }

        // The innermost occurrence at the cursor: a method's occurrence lies inside its class's,
        // and taking the first match returned the class (LSP uses 0-indexed positions).
        // A definition's occurrence covers the whole declaration, body included: only a caret on its name means it.
        val occurrence = origin.document.occurrences
            .filter { occ -> occ.range.contains(cursor.line, cursor.character) }
            .filter { occ ->
                occ.role != OccurrenceRole.DEFINITION ||
                    originText.namesDefinitionAt(position, occ.range.asPositions(), index.findSymbol(occ.symbol)?.name)
            }
            .minWithOrNull(
                compareBy(
                    { it.range.endLine - it.range.startLine },
                    { it.range.span() },
                    { if (it.role == OccurrenceRole.IMPORT) 1 else 0 },
                ),
            )

        if (occurrence == null) {
            logger.debug { "No occurrence found at ${position.line}:${position.character}" }
            return
        }

        logger.debug { "Found occurrence for symbol ${occurrence.symbol} with role ${occurrence.role}" }

        val symbol = index.findSymbol(occurrence.symbol)
        val indexed = searchTarget(occurrence, symbol, query.symbolName)
        if (symbol?.kind == SymbolKind.VARIABLE || symbol?.kind == SymbolKind.PARAMETER || indexed == null) {
            logger.debug { "Not searching the workspace for local or unnamed ${occurrence.symbol}" }
            return
        }
        val (target, name) = indexed
        index.findReferenceDocuments(target).forEach { (referenceUri, snapshot) ->
            snapshot.referenceLocations(
                referenceUri,
                target,
                name,
                query.includeDeclaration,
            ).forEach { named ->
                val key = "${named.uri}:${named.range.start.line}:${named.range.start.character}"
                if (emittedLocations.add(key)) send(named)
            }
        }
    }

    /**
     * Context for reference resolution.
     */
    private data class ReferenceContext(
        val documentUri: URI,
        val compiled: CompiledDocumentSnapshot,
        val source: TextIndex,
        val targetNode: ASTNode,
    ) {
        val visitor get() = compiled.parseResult.astModel
        val symbolTable get() = compiled.parseResult.symbolTable
        val parameterOrigins = ParameterOrigins(visitor, documentUri)
    }

    /**
     * Parameters for processing a node reference.
     */
    private class NodeSearchContext(
        val definition: ASTNode,
        val visitor: GroovyAstModel,
        val symbolTable: com.github.albertocavalcante.groovyparser.ast.SymbolTable,
        val includeDeclaration: Boolean,
        val state: ReferenceScanState,
    )

    private class ReferenceScanState(
        val emittedLocations: MutableSet<String>,
        val capturedSources: Map<URI, TextIndex>,
        val parameterOrigins: ParameterOrigins,
        val strict: Boolean = false,
        val typeAliases: Set<String> = emptySet(),
    ) {
        val declarationRanges = HashMap<URI, DeclarationRanges>()
        val parameterRanges = HashMap<URI, ParameterSourceRanges>()
        val classDeclarations: MutableSet<ClassNode> = Collections.newSetFromMap(IdentityHashMap())

        fun typeReferenceNames(node: ASTNode, name: String, visitor: GroovyAstModel): Set<String>? {
            val typeUse = node is ConstructorCallExpression && !node.isSpecialCall || node is ClassExpression ||
                node is ClassNode && node !in classDeclarations && visitor.getParent(node) !is ImportNode
            if (!typeUse) return null
            return if (strict) setOf(name) else typeAliases + name
        }
    }

    private sealed interface CursorLookup {
        data object None : CursorLookup
        data object OffDeclarationName : CursorLookup
        data class Found(val context: ReferenceContext) : CursorLookup
    }

    private fun lookupReferenceContext(uri: String, position: Position): CursorLookup {
        val documentUri = URI.create(uri)
        val compiled = compilationService.getCompiledSnapshot(documentUri) ?: return CursorLookup.None
        val source = TextIndex(compiled.sourceText)
        val targetNode = source.codePointPosition(position)?.toGroovyPosition()
            ?.let { compiled.parseResult.astModel.getNodeAt(documentUri, it) }
            ?: return CursorLookup.None
        return when {
            !targetNode.isNamedAt(position, source) -> CursorLookup.OffDeclarationName
            targetNode.isReferenceableSymbol() -> CursorLookup.Found(
                ReferenceContext(documentUri, compiled, source, targetNode),
            )
            else -> CursorLookup.None
        }
    }

    /**
     * Resolve the target node to its definition.
     */
    private fun resolveTargetDefinition(context: ReferenceContext): ASTNode? {
        // INSIGHT from fork-groovy-language-server: Get definition directly from the target node
        // For VariableExpression, this should return accessedVariable which unifies all references
        val definition = context.targetNode.resolveToDefinition(context.visitor, context.symbolTable, strict = false)

        // CRITICAL FIX: If position finder returned ClassNode but we have a VariableExpression nearby,
        // we might need to find the actual VariableExpression we're looking for
        val adjustedDefinition = when {
            // If we get a ClassNode but the context suggests we're looking for a variable
            context.targetNode is ClassNode &&
                definition is ClassNode -> {
                // Try to find a VariableExpression at the same position that might be the real target
                val targetLineNumber = context.targetNode.lineNumber
                val targetColumnNumber = context.targetNode.columnNumber

                if (targetLineNumber > 0 && targetColumnNumber > 0) {
                    // Look for VariableExpression nodes at or near this position
                    val allNodes = context.visitor.getAllNodes()
                    val variableAtPosition = allNodes
                        .filterIsInstance<VariableExpression>()
                        .find { varNode ->
                            varNode.lineNumber > 0 && varNode.columnNumber > 0 &&
                                varNode.lineNumber == targetLineNumber &&
                                kotlin.math.abs(varNode.columnNumber - targetColumnNumber) <= 2
                        }

                    // If we found a VariableExpression, use its definition instead
                    variableAtPosition?.resolveToDefinition(
                        context.visitor,
                        context.symbolTable,
                        strict = false,
                    ) ?: definition
                } else {
                    definition
                }
            }

            else -> definition
        }

        if (adjustedDefinition == null) {
            logger.debug { "Could not resolve definition for node" }
            return null
        }
        return if (adjustedDefinition is Parameter) {
            context.sourceParameterOrIdentity(adjustedDefinition)
        } else {
            adjustedDefinition
        }
    }

    /** Public reads can follow a compiler-owned binding even when no source declaration can be proved. */
    private fun ReferenceContext.sourceParameterOrIdentity(parameter: Parameter): Parameter = try {
        parameterOrigins.source(parameter)
    } catch (e: IllegalStateException) {
        rethrowIfCancellationOrError(e)
        parameter
    }

    /**
     * Find all references to the given definition node using AST analysis.
     *
     * @param definition The definition node to find references for
     * @param visitor The AST model
     * @param symbolTable The symbol table
     * @param includeDeclaration Whether to include the declaration
     * @param emittedLocations Set of already emitted location keys for deduplication
     */
    private suspend fun ProducerScope<Location>.findReferences(
        definition: ASTNode,
        visitor: GroovyAstModel,
        symbolTable: com.github.albertocavalcante.groovyparser.ast.SymbolTable,
        includeDeclaration: Boolean,
        state: ReferenceScanState,
    ) {
        state.classDeclarations.addAll(visitor.getAllClassNodes())
        val searchContext = NodeSearchContext(
            definition = definition,
            visitor = visitor,
            symbolTable = symbolTable,
            includeDeclaration = includeDeclaration,
            state = state,
        )
        visitor.getAllNodes()
            .filter { it.hasValidPosition() }
            .forEach { node -> processNode(node, searchContext) }
    }

    /**
     * Process a single node to check if it references our target definition.
     *
     * CRITICAL GROOVY AST INSIGHT: Groovy creates different VariableExpression objects for each
     * reference to the same variable, but they all share the same `accessedVariable` property
     * that points to the original declaration. This means we cannot use simple object identity
     * comparison (===) for VariableExpressions - we must compare their accessedVariable instead.
     *
     * Example: For code "def x = 1; x + 2; x * 3"
     * - Declaration VariableExpression: accessedVariable points to itself
     * - First reference: accessedVariable points to declaration
     * - Second reference: accessedVariable points to declaration
     * All three are different objects but share the same accessedVariable reference!
     */
    private suspend fun ProducerScope<Location>.processNode(node: ASTNode, ctx: NodeSearchContext) {
        // A type parameter (`T` of `<T extends Service>`) redirects to its bound but spells only its own name.
        if (node is ClassNode && node.isGenericsPlaceHolder) return
        // Likewise a class literal or call receiver (`T.class`, `T.foo()`, `new T()`) typed by a type parameter: the
        // placeholder redirects to the bound, which may be the class itself, but the use is the parameter's.
        if (isTypedByTypeParameter(node)) return
        val nodeDefinition = node.resolveReferenceTarget(ctx.definition, ctx.visitor, ctx.symbolTable)

        // Simple and robust matching using .equals() like fork-groovy-language-server
        // INSIGHT: By returning accessedVariable as definition for VariableExpression,
        // all references naturally resolve to the same definition, making comparison simple

        val isMatchingDefinition = when (nodeDefinition) {
            null -> false
            ctx.definition -> true
            // A held parse preserves declaration identity; name/type equality cannot establish lexical ownership.
            is Parameter -> {
                if (ctx.definition is Parameter) {
                    ctx.state.parametersMatch(nodeDefinition, ctx.definition)
                } else {
                    false
                }
            }

            else -> false
        }

        if (!isMatchingDefinition) return

        // CRITICAL FIX: Don't emit DeclarationExpressions as references - only their inner VariableExpression
        // This prevents double-counting when we have both "def localVar" (DeclarationExpression) and
        // "localVar" (VariableExpression) matching the same definition
        if (node is DeclarationExpression) {
            return // Skip DeclarationExpression - we'll emit its VariableExpression separately
        }

        val isPartOfDeclaration = node.isPartOfDeclaration(ctx.visitor, ctx.state)
        logger.debug {
            "Node ${node.javaClass.simpleName} at ${node.lineNumber}:${node.columnNumber} - " +
                "isPartOfDeclaration: $isPartOfDeclaration, includeDeclaration: ${ctx.includeDeclaration}"
        }

        if (ctx.includeDeclaration || !isPartOfDeclaration) {
            emitUniqueLocation(
                node,
                node.referenceName(ctx.definition),
                ctx.visitor,
                ctx.state,
            )
        }
    }

    private fun ReferenceScanState.parametersMatch(candidate: Parameter, target: Parameter): Boolean = try {
        parameterOrigins.matches(candidate, target)
    } catch (e: IllegalStateException) {
        rethrowIfCancellationOrError(e)
        if (strict) throw e
        false
    }

    /**
     * Check if a node is part of a declaration.
     */
    private fun ASTNode.isPartOfDeclaration(visitor: GroovyAstModel, state: ReferenceScanState): Boolean = when (this) {
        is Parameter -> true
        is MethodNode -> true
        is FieldNode -> true
        is PropertyNode -> true
        is ClassNode -> this in state.classDeclarations
        is VariableExpression -> {
            val parent = visitor.getParent(this)
            val isDecl = parent is DeclarationExpression &&
                parent.leftExpression == this
            if (isDecl) {
                logger.debug { "Found variable ${this.name} as part of declaration" }
            }
            isDecl
        }

        else -> false
    }

    /**
     * Check if this node has valid position information for LSP.
     */
    private fun ASTNode.hasValidPosition(): Boolean = lineNumber > 0 && columnNumber > 0

    /**
     * Check if this node represents a referenceable symbol.
     * Groups related node types to reduce cyclomatic complexity.
     */
    private fun ASTNode.isReferenceableSymbol(): Boolean =
        // Subclasses the exact-class set would miss: InnerClassNode (nested classes) and ConstructorNode.
        REFERENCEABLE_TYPES.contains(this::class) ||
            this is ClassNode ||
            this is MethodNode ||
            isStaticMethodCall()

    /**
     * Emit a location for this node if it hasn't been seen before.
     */
    private suspend fun ProducerScope<Location>.emitUniqueLocation(
        node: ASTNode,
        name: String?,
        visitor: GroovyAstModel,
        state: ReferenceScanState,
    ) {
        val location = node.nameLocation(name, visitor, state) ?: return
        val key = "${location.uri}:${location.range.start.line}:${location.range.start.character}"
        if (state.emittedLocations.add(key)) {
            send(location)
        }
    }

    /**
     * The location of the identifier [name] in this node, not the whole node: a method declaration
     * would otherwise cover its body, and a call its receiver and arguments. Call and property names
     * have their own AST nodes; elsewhere the name is found in the compiled source text. Null when
     * the node does not contain the name, so such a node is never reported.
     */
    private fun ASTNode.nameLocation(name: String?, visitor: GroovyAstModel, state: ReferenceScanState): Location? {
        val nodeLocation = toLspLocation(visitor)
        check(nodeLocation != null || !state.strict) { "Missing rename reference location" }
        if (nodeLocation == null) return null
        if (name == null) return nodeLocation
        val searchIn = referenceRange(nodeLocation, visitor, state)
        val nodeUri = URI.create(nodeLocation.uri)
        val index = state.capturedSources[nodeUri]
        check(index != null || !state.strict) { "No captured rename source for ${nodeLocation.uri}" }
        return index?.let { captured ->
            state.sourceRange(searchIn, captured)?.let { sourceRange ->
                val typeNames = state.typeReferenceNames(this, name, visitor)
                val range = if (typeNames != null) {
                    typeReferenceRange(captured, sourceRange, typeNames)
                } else {
                    identifierRange(name, captured, sourceRange, state, nodeUri)
                }
                check(range != null || !state.strict) { "Missing rename identifier in captured source" }
                range?.let { Location(nodeLocation.uri, it) }
            }
        }
    }

    private fun ASTNode.referenceRange(
        nodeLocation: Location,
        visitor: GroovyAstModel,
        state: ReferenceScanState,
    ): Range {
        val nameNode = when (this) {
            is ConstructorCallExpression -> return type.toLspRange() ?: nodeLocation.range
            is ClassExpression -> return type.toLspRange() ?: nodeLocation.range
            is MethodCallExpression -> method
            is PropertyExpression -> property
            else -> null
        }
        val namedLocation = nameNode?.toLspLocation(visitor)
        check(nameNode == null || namedLocation != null || !state.strict) { "Missing rename member location" }
        return namedLocation?.range ?: nodeLocation.range
    }

    private fun ReferenceScanState.sourceRange(range: Range, index: TextIndex): Range? {
        val converted = index.utf16Range(range)
        check(converted != null || !strict) { "Invalid rename source range" }
        return converted
    }

    private fun ASTNode.identifierRange(
        name: String,
        index: TextIndex,
        searchIn: Range,
        state: ReferenceScanState,
        uri: URI,
    ): Range? {
        // A return type or annotation can have exactly the same spelling as the method.
        if (this is MethodNode && this.name == name && !isConstructor) {
            return state.declarationRanges.getOrPut(uri) { DeclarationRanges(index) }.methodName(this)
        }
        // Rename cannot edit an alias spelling to the declaration's new name, so its scan must fail closed.
        if (isStaticMethodCall()) return staticMethodCallSelectorRange(index, allowAliases = !state.strict)
        if (this !is Parameter) return firstNameOccurrence(index, searchIn, name)
        val ranges = state.parameterRanges.getOrPut(uri) { ParameterSourceRanges(index) }
        val span = ranges.name(this) ?: return null
        return Range(Position(span.line, span.start), Position(span.line, span.start + span.length))
    }
}

private fun isTypeParameterReference(target: ASTNode, definition: ASTNode?): Boolean =
    (target is ClassNode && target.isGenericsPlaceHolder) ||
        isTypedByTypeParameter(target) ||
        (definition is ClassNode && definition.isGenericsPlaceHolder)

private val REFERENCEABLE_TYPES = setOf(
    // Variable-related nodes
    VariableExpression::class,
    DeclarationExpression::class,
    Parameter::class,
    Variable::class,
    // Method and field nodes
    MethodCallExpression::class,
    MethodNode::class,
    FieldNode::class,
    PropertyNode::class,
    PropertyExpression::class,
    // Class-related nodes
    ClassNode::class,
    ClassExpression::class,
    ConstructorCallExpression::class,
    // Import nodes
    ImportNode::class,
)

/**
 * Runs one phase of a reference scan. A failure is rethrown as [ReferenceScanFailedException] instead of
 * being logged: a flow that completes after a failed phase is a partial list the client cannot tell from a
 * complete one. Cancellation passes through untouched; failures of other kinds propagate as they are.
 */
private inline fun <T> scanning(logger: KLogger, phase: ReferenceScanPhase, block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: GroovyLspException) {
    logger.error(e) { "LSP error scanning ${phase.label} for references" }
    throw ReferenceScanFailedException(phase, e)
} catch (e: IllegalArgumentException) {
    logger.error(e) { "Invalid arguments scanning ${phase.label} for references" }
    throw ReferenceScanFailedException(phase, e)
} catch (e: IllegalStateException) {
    logger.error(e) { "Invalid state scanning ${phase.label} for references" }
    throw ReferenceScanFailedException(phase, e)
}

private fun com.github.albertocavalcante.gvy.semantics.db.Range.asPositions(): Range =
    Range(Position(startLine, startColumn), Position(endLine, endColumn))

/** Column span on a single line; a large value for multi-line ranges, which sort after it. */
private fun com.github.albertocavalcante.gvy.semantics.db.Range.span(): Int =
    if (startLine == endLine) endColumn - startColumn else Int.MAX_VALUE

/**
 * The symbol id and source name to search the workspace for, from the [occurrence] at the cursor; null when there is
 * no name. A `new Foo(..)` resolves to the class in the document phase, so the workspace phase answers for the
 * class too, not for the one constructor that call occurrence names; a constructor declaration is its own target.
 * A constructor's AST name is `<init>`, while the source spells the class name, which the index keeps as its name.
 */
private fun searchTarget(
    occurrence: SymbolOccurrence,
    symbol: SymbolInfo?,
    symbolName: String?,
): Pair<String, String>? {
    val constructor = symbol?.takeIf { it.kind == SymbolKind.CONSTRUCTOR }
        ?: return (symbolName ?: symbol?.name)?.let { occurrence.symbol to it }
    val target = if (occurrence.role == OccurrenceRole.DEFINITION) occurrence.symbol else constructor.owner
    return target?.let { it to constructor.name }
}
