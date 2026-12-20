// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.folding

import com.github.albertocavalcante.groovyparser.api.model.CommentFact
import com.github.albertocavalcante.groovyparser.api.model.DocumentFoldingFacts
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import org.eclipse.lsp4j.FoldingRange
import org.eclipse.lsp4j.FoldingRangeKind
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import com.github.albertocavalcante.groovyparser.api.model.Range as SyntaxRange

/** Builds folding ranges purely from captured source text and compiler-free [DocumentFoldingFacts]. */
internal fun buildFoldingRanges(
    source: String,
    facts: DocumentFoldingFacts,
    checkCancelled: () -> Unit,
): List<FoldingRange> = FoldingRangeBuilder(TextIndex(source), facts).build(checkCancelled)

/** Pure projection from [DocumentFoldingFacts] to LSP [FoldingRange]s; no compiler AST or lexer dependency. */
internal class FoldingRangeBuilder(private val index: TextIndex, private val facts: DocumentFoldingFacts) {
    private data class Span(val start: Int, val end: Int)
    private data class ResolvedComment(val span: Span, val block: Boolean)

    fun build(checkCancelled: () -> Unit): List<FoldingRange> {
        val comments = resolveComments(checkCancelled)
        val structures = facts.structuralRanges.mapNotNull { syntaxRange ->
            checkCancelled()
            // Preserve the established class/method convention: leave the closing-brace line visible.
            projectRange(syntaxRange)?.let { fold(it.start.line, it.end.line - 1, FoldingRangeKind.Region) }
        }
        val commentFolds = comments.filter { it.block }.mapNotNull {
            checkCancelled()
            fold(index.positionOf(it.span.start).line, index.positionOf(it.span.end).line, FoldingRangeKind.Comment)
        }
        return (structures + commentFolds + imports(comments.map { it.span }, checkCancelled))
            .distinctBy { Triple(it.startLine, it.endLine, it.kind) }
            .sortedWith(compareBy<FoldingRange> { it.startLine }.thenByDescending { it.endLine }.thenBy { it.kind })
            .take(MAX_FOLDING_RANGES)
    }

    private fun projectRange(range: SyntaxRange): Range? = index.utf16Range(
        Range(
            Position(range.start.line - 1, range.start.column - 1),
            Position(range.end.line - 1, range.end.column - 1),
        ),
    )?.takeIf { index.offsetOf(it.start) <= index.offsetOf(it.end) }

    private fun imports(comments: List<Span>, checkCancelled: () -> Unit): List<FoldingRange> {
        val imports = facts.importRanges.mapNotNull { syntaxRange ->
            checkCancelled()
            projectRange(syntaxRange)?.let { range -> Span(index.offsetOf(range.start), index.offsetOf(range.end)) }
        }.distinct().sortedBy { it.start }
        val folds = mutableListOf<FoldingRange>()
        var group: Span? = null
        for (next in imports) {
            checkCancelled()
            val previous = group
            if (previous == null) {
                group = next
            } else if (trivia(previous.end, next.start, comments, checkCancelled)) {
                group = Span(previous.start, maxOf(previous.end, next.end))
            } else {
                importFold(previous)?.let { folds.add(it) }
                group = next
            }
        }
        group?.let { importFold(it) }?.let { folds.add(it) }
        return folds
    }

    private fun importFold(span: Span): FoldingRange? =
        fold(index.positionOf(span.start).line, index.positionOf(span.end).line, FoldingRangeKind.Imports)

    private fun trivia(start: Int, end: Int, comments: List<Span>, checkCancelled: () -> Unit): Boolean {
        var at = start
        while (at < end) {
            checkCancelled()
            if (index.text[at].isWhitespace() || index.text[at] == ';') {
                at++
            } else {
                val found = comments.binarySearchBy(at) { it.start }
                val previous = if (found >= 0) found else -found - 2
                val comment = comments.getOrNull(previous) ?: return false
                if (at < comment.start || at >= comment.end || comment.end > end) return false
                at = comment.end
            }
        }
        return true
    }

    private fun resolveComments(checkCancelled: () -> Unit): List<ResolvedComment> = facts.comments.mapNotNull { fact ->
        checkCancelled()
        commentSpan(fact)?.let { ResolvedComment(it, fact.isBlock) }
    }.sortedBy { it.span.start }

    private fun commentSpan(fact: CommentFact): Span? {
        val position = index.utf16Position(Position(fact.start.line - 1, fact.start.column - 1)) ?: return null
        val start = index.offsetOf(position)
        val text = fact.text
        return if (text.length <= index.text.length - start && index.text.regionMatches(start, text, 0, text.length)) {
            Span(start, start + text.length)
        } else {
            null
        }
    }

    private fun fold(start: Int, end: Int, kind: String): FoldingRange? =
        if (end > start) FoldingRange(start, end).apply { this.kind = kind } else null

    companion object {
        internal const val MAX_FOLDING_RANGES = 10_000
    }
}
