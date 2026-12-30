// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition.resolution

import com.github.albertocavalcante.gvy.gls.indexing.WorkspaceSymbolIndex
import com.github.albertocavalcante.gvy.gls.providers.definition.DefinitionResolver
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.gvy.gls.utils.firstNameOccurrence
import com.github.albertocavalcante.gvy.semantics.db.IndexedDefinition
import com.github.albertocavalcante.gvy.semantics.db.OccurrenceRole
import com.github.albertocavalcante.gvy.semantics.db.SemanticDocument
import com.github.albertocavalcante.gvy.semantics.db.SemanticDocumentSnapshot
import com.github.albertocavalcante.gvy.semantics.db.Symbol
import com.github.albertocavalcante.gvy.semantics.db.SymbolOccurrence
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.ast.ImportNode
import java.io.IOException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.FileSystemNotFoundException
import java.nio.file.Files
import java.nio.file.Paths
import com.github.albertocavalcante.gvy.semantics.db.Range as SemanticRange
import org.eclipse.lsp4j.Position as LspPosition
import org.eclipse.lsp4j.Range as LspRange

/**
 * Resolves symbols using SemanticDB and WorkspaceSymbolIndex for full cross-file resolution.
 *
 * This strategy handles cross-file resolution for all symbol types:
 * - Methods (cross-file method calls)
 * - Fields (cross-file field access)
 * - Properties (cross-file property access)
 * - Constructors (cross-file constructor calls)
 * - Inherited members (methods/fields from parent classes)
 *
 * **Priority: MEDIUM** - runs after LocalSymbol (same-file) but before GlobalClass (class-only).
 *
 * Uses the SemanticDB to find occurrences at the cursor position, then resolves them
 * to definitions using the WorkspaceSymbolIndex.
 *
 * @property workspaceSymbolIndex Index for workspace-wide symbol lookup (provides access to SemanticDB)
 */
class SemanticDBResolutionStrategy(private val workspaceSymbolIndex: WorkspaceSymbolIndex) : SymbolResolutionStrategy {

    private val logger = KotlinLogging.logger {}

    @Suppress("ReturnCount") // Multiple validation checks require early returns
    override suspend fun resolve(context: ResolutionContext): ResolutionResult {
        logger.debug { "Attempting SemanticDB resolution at ${context.documentUri}:${context.position}" }

        if (context.targetNode is ImportNode) {
            logger.debug { "Skipping SemanticDB resolution for ImportNode" }
            return SymbolResolutionStrategy.notApplicable(STRATEGY_NAME)
        }

        // 1. Get SemanticDocumentSnapshot for current file
        val snapshot = workspaceSymbolIndex.getDocumentSnapshot(context.documentUri)
        if (snapshot == null) {
            logger.debug { "No SemanticDocument found for ${context.documentUri}" }
            return SymbolResolutionStrategy.notApplicable(STRATEGY_NAME)
        }

        // 2. Find closest/smallest SymbolOccurrence at cursor position
        val occurrence = selectOccurrence(snapshot, context)
        if (occurrence == null) {
            logger.debug {
                "No occurrence found at ${context.documentUri}:${context.position.line}:${context.position.character}"
            }
            return SymbolResolutionStrategy.notApplicable(STRATEGY_NAME)
        }

        logger.debug { "Found occurrence for symbol: ${occurrence.symbol} at cursor position" }

        // 3. Use WorkspaceSymbolIndex to find definition and its source text atomically
        val definition = workspaceSymbolIndex.findDefinitionSnapshot(occurrence.symbol)
        if (definition == null) {
            logger.debug { "Symbol ${occurrence.symbol} not found in workspace index" }
            return SymbolResolutionStrategy.notFound("Symbol not found in workspace index", STRATEGY_NAME)
        }

        logger.debug { "Resolved symbol ${occurrence.symbol} to ${definition.uri}" }

        val targetSource = targetSourceText(definition, context)
        val targetRange = toProtocolRange(definition.symbol.range, targetSource)
        val symbolName = definition.symbol.name.ifEmpty { Symbol(occurrence.symbol).member }

        // 4. Return DefinitionResult.Binary (we don't have access to AST nodes in this strategy)
        // The LSP will handle loading the source when the user navigates to the definition
        return SymbolResolutionStrategy.found(
            DefinitionResolver.DefinitionResult.Binary(
                uri = definition.uri,
                name = symbolName,
                range = targetRange,
            ),
        )
    }

    private fun selectOccurrence(snapshot: SemanticDocumentSnapshot, context: ResolutionContext): SymbolOccurrence? {
        val line = context.position.line
        val char = context.position.character
        val sourceText = snapshot.sourceText
            ?: context.compilationService?.getCompiledSnapshot(context.documentUri)?.sourceText
            ?: context.compilationService?.documents?.get(context.documentUri)
        val sourceIndex by lazy(LazyThreadSafetyMode.NONE) { sourceText?.let(::TextIndex) }

        return snapshot.document.occurrences
            .asSequence()
            .filter { it.role != OccurrenceRole.IMPORT && it.range.contains(line, char) }
            // The type a member declares is inside the member's occurrence; a type use means a class, not it.
            .filter { !context.isMemberTypeUse || it.symbol.endsWith(CLASS_SYMBOL_SUFFIX) }
            .filter { matchesOccurrence(snapshot.document, it, line, char, sourceIndex) }
            .minWithOrNull(OCCURRENCE_ORDER)
    }

    private fun matchesOccurrence(
        document: SemanticDocument,
        occurrence: SymbolOccurrence,
        line: Int,
        column: Int,
        sourceIndex: TextIndex?,
    ): Boolean = when {
        occurrence.role != OccurrenceRole.DEFINITION -> true
        // Without source text we cannot verify that a cursor inside a multi-line definition lies on its name.
        sourceIndex == null -> occurrence.range.startLine == occurrence.range.endLine
        else -> declarationContains(document, occurrence, line, column, sourceIndex)
    }

    // Definitions cover whole AST nodes; a cursor in a body/comment must not select its enclosing declaration.
    private fun declarationContains(
        document: SemanticDocument,
        occurrence: SymbolOccurrence,
        line: Int,
        column: Int,
        sourceIndex: TextIndex,
    ): Boolean {
        val symbol = document.symbols.firstOrNull {
            it.symbol == occurrence.symbol && it.range == occurrence.range
        }
        val cursor = sourceIndex.utf16Position(LspPosition(line, column))
        val range = sourceIndex.utf16Range(occurrence.range.toLspRange())
        val nameRange = if (symbol != null && range != null) {
            firstNameOccurrence(sourceIndex, range, symbol.name.substringAfterLast('$'))
        } else {
            null
        }
        return cursor != null && nameRange != null && nameRange.containsPosition(cursor)
    }

    private fun targetSourceText(definition: IndexedDefinition, context: ResolutionContext): String? =
        definition.sourceText
            ?: context.compilationService?.getCompiledSnapshot(definition.uri)?.sourceText
            ?: context.compilationService?.documents?.get(definition.uri)
            ?: readLocalFile(definition.uri)

    private fun readLocalFile(uri: URI): String? = if (uri.scheme != FILE_SCHEME) {
        null
    } else {
        try {
            val path = Paths.get(uri)
            if (Files.isRegularFile(path)) Files.readString(path, StandardCharsets.UTF_8) else null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: FileSystemNotFoundException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    private fun toProtocolRange(range: SemanticRange, targetSource: String?): LspRange {
        val rawRange = range.toLspRange()
        return targetSource?.let { TextIndex(it).utf16Range(rawRange) } ?: rawRange
    }

    private fun SemanticRange.toLspRange(): LspRange =
        LspRange(LspPosition(startLine, startColumn), LspPosition(endLine, endColumn))

    private fun LspRange.containsPosition(position: LspPosition): Boolean =
        compareValuesBy(position, start, { it.line }, { it.character }) >= 0 &&
            compareValuesBy(position, end, { it.line }, { it.character }) < 0

    companion object {
        private const val STRATEGY_NAME = "SemanticDB"
        private const val FILE_SCHEME = "file"

        /** A class symbol id ends with `#`; see `Symbol`. */
        private const val CLASS_SYMBOL_SUFFIX = "#"

        /** Prefer single-line occurrences over multi-line ones, then narrower spans. */
        private val OCCURRENCE_ORDER = compareBy<SymbolOccurrence>(
            { it.range.endLine - it.range.startLine },
            { it.range.endColumn - it.range.startColumn },
        )
    }
}
