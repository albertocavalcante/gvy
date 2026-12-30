// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion.strategy

import com.github.albertocavalcante.groovyparser.ast.containsPosition
import com.github.albertocavalcante.groovyparser.ast.isScriptSafe
import com.github.albertocavalcante.groovyparser.tokens.TokenContext
import com.github.albertocavalcante.gvy.gls.dsl.completion.CompletionsBuilder
import com.github.albertocavalcante.gvy.gls.dsl.completion.completions
import com.github.albertocavalcante.gvy.gls.providers.completion.CompletionContext
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.gvy.spock.SpecificationStatus
import com.github.albertocavalcante.gvy.spock.SpockDataVariables
import com.github.albertocavalcante.gvy.spock.SpockDetector
import com.github.albertocavalcante.gvy.spock.SpockSourceContext
import io.github.oshai.kotlinlogging.KotlinLogging
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.Position

/**
 * Completion strategy for Spock framework features.
 *
 * Provides completions for:
 * - Spock block labels at statement starts
 * - Data variables from the owning feature, including declarations later in the where block
 *
 * This strategy only activates when:
 * 1. The file is detected as a Spock specification
 * 2. No other completion context is detected (not member access, type parameter, etc.)
 * 3. The cursor is at a statement start or a data-variable prefix
 * 4. The cursor is not in a comment or string literal
 */
internal class SpockCompletionStrategy : CompletionStrategy {
    private val logger = KotlinLogging.logger {}

    override suspend fun complete(context: CompletionStrategyContext): CompletionResult {
        val base = context.baseContext
        val textIndex = TextIndex(base.content)
        val lineRange = textIndex.lineRange(base.line)
        if (lineRange == null || context.contextType != null) {
            return CompletionStrategy.notApplicable("SpockCompletionStrategy")
        }
        val line = base.content.substring(textIndex.offsetOf(lineRange.start), textIndex.offsetOf(lineRange.end))
        val safeChar = base.character.coerceIn(0, line.length)
        val cursorPosition = Position(base.line, safeChar)
        val offset = textIndex.offsetOf(cursorPosition)
        val parserPosition = textIndex.codePointPosition(cursorPosition) ?: cursorPosition
        val source = base.moduleNode?.let { SpockSourceContext.from(it, isPartial = false) }
        val isSpockSpec = isSpecificationAt(context, source, parserPosition)
        if (!isSpockSpec || isInCommentOrString(base, line, offset)) {
            return CompletionStrategy.notApplicable("SpockCompletionStrategy")
        }
        val dataItems = source?.let { dataCompletions(context, line, safeChar, it, parserPosition) }.orEmpty()
        val labelPrefix = blockLabelPrefixBeforeCursor(line, safeChar)
        val labels = if (labelPrefix != null) {
            completions { addSpockBlockLabels(labelPrefix) }
        } else {
            emptyList()
        }
        val items = labels + dataItems
        return if (items.isEmpty()) {
            CompletionStrategy.notApplicable("SpockCompletionStrategy")
        } else {
            CompletionStrategy.found(items)
        }
    }

    /**
     * Whether the cursor sits in a Spock specification (#974). A confident AST verdict for the declared
     * owner at the cursor decides; anonymous bodies belong to their declaring spec. An UNCERTAIN
     * verdict or a missing AST keeps the previous text heuristic. A cursor in script code also falls
     * back, but only because Groovy gives the synthetic script class no source position, so
     * `declaredOwnerAt` finds no owner there; it is not an explicit script check.
     *
     * Retained fallback (#1211 boundaries), [SpockDetector.isLikelySpockSpec]:
     * - Purpose: keep block-label completion for files the AST cannot classify, including script code
     *   and edits whose compile has no AST.
     * - Missing evidence: a declared owner with a confident verdict.
     * - Known failure modes: text markers (a `spock.` import or `given:`-style labels outside comments and
     *   strings) can enable labels in a non-spec file, and a spec with no markers gets none.
     * - Permitted outputs: completion suggestions only; never diagnostics or edits.
     * - Tests: `uncertain classes keep today's heuristic` and the text-heuristic cases in
     *   `SpockBlockCompletionTest`.
     * - Replacement: target evidence for UNCERTAIN owners (#1285 step 2, #1211 row 5), and partial-AST
     *   recovery for the no-AST case.
     *
     * Limitation: the strategy sees only `moduleNode`, not the compile result, so the source context is
     * built with `isPartial = false` even when the parse reported errors.
     */
    private fun isSpecificationAt(
        context: CompletionStrategyContext,
        source: SpockSourceContext.Available?,
        parserPosition: Position,
    ): Boolean {
        val base = context.baseContext
        val owner = source?.declaredOwnerAt(parserPosition.line, parserPosition.character)
        return when (owner?.status) {
            SpecificationStatus.SPECIFICATION -> true
            SpecificationStatus.NOT_SPECIFICATION -> false
            SpecificationStatus.UNCERTAIN, null -> SpockDetector.isLikelySpockSpec(base.uri, base.content).also {
                logger.trace { "Spock completion fallback at ${base.uri}:${base.line} (${owner?.evidence}): $it" }
            }
        }
    }

    private fun dataCompletions(
        context: CompletionStrategyContext,
        line: String,
        safeChar: Int,
        source: SpockSourceContext.Available,
        parserPosition: Position,
    ): List<CompletionItem> {
        val base = context.baseContext
        val module = base.moduleNode ?: return emptyList()
        val prefix = line.take(safeChar)
            .takeLastWhile { Character.isJavaIdentifierPart(it) }
        val names = source.classes.filter { owner -> !owner.classNode.isScriptSafe() && owner.isSpecification(module) }
            .map { it.classNode }
            .flatMap { it.methods }
            .filter { it.containsPosition(parserPosition.line, parserPosition.character) }
            .flatMap { SpockDataVariables.extract(it).keys }
            .distinct()
            .filter { it.startsWith(prefix) }
        return completions {
            names.forEach { name ->
                completion {
                    label(name)
                    kind(CompletionItemKind.Variable)
                    detail("Spock data variable")
                    insertText(name)
                }
            }
        }
    }

    private fun CompletionsBuilder.addSpockBlockLabels(prefix: String) {
        BLOCK_LABELS
            .filter { (label, _) -> label.startsWith(prefix) }
            .forEach { (label, doc) ->
                completion {
                    label(label)
                    kind(CompletionItemKind.Keyword)
                    detail("Spock block label")
                    documentation(doc)
                    insertText(label)
                    // Sort ahead of general keywords
                    sortText("0-$label")
                }
            }
    }

    private fun isInCommentOrString(base: CompletionContext, line: String, offset: Int): Boolean {
        val tokenIndex = base.tokenIndex ?: return false
        if (tokenIndex.isInCommentOrString(offset)) return true
        val mayBeLineComment = "//" in line || (base.line == 0 && line.startsWith("#!"))
        val hasLineCharBefore = offset > 0 && base.content[offset - 1] != '\n' && base.content[offset - 1] != '\r'
        return mayBeLineComment && hasLineCharBefore &&
            tokenIndex.contextAt(offset - 1).fold({ false }) { it is TokenContext.LineComment }
    }

    /**
     * Returns the identifier prefix after leading indentation before the cursor, or `null` when
     * non-identifier code precedes it on the line. An empty string indicates indentation-only before
     * the cursor; a non-empty identifier prefix allows Spock block labels to complete mid-typing.
     */
    private fun blockLabelPrefixBeforeCursor(line: String, safeChar: Int): String? {
        val beforeCursor = line.substring(0, safeChar)
        val afterIndent = beforeCursor.dropWhile { it == ' ' || it == '\t' }
        val isIdentifierPrefix = afterIndent.isEmpty() ||
            (Character.isJavaIdentifierStart(afterIndent.first()) && afterIndent.all(Character::isJavaIdentifierPart))
        return afterIndent.takeIf { isIdentifierPrefix }
    }

    companion object {
        /**
         * Spock block labels with their descriptions.
         * These labels are used to structure test methods in Spock specifications.
         */
        val BLOCK_LABELS = listOf(
            "given:" to "Spock setup block",
            "setup:" to "Spock setup block (alias of given)",
            "when:" to "Spock action block",
            "then:" to "Spock assertion block",
            "expect:" to "Spock combined when/then block",
            "where:" to "Spock data-driven block",
            "cleanup:" to "Spock cleanup block",
            "and:" to "Spock block continuation",
        )
    }
}
