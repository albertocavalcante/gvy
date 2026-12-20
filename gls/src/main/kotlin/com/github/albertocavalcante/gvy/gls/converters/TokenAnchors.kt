// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.converters

import com.github.albertocavalcante.groovyparser.ast.SafePosition
import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.gvy.source.Line
import com.github.albertocavalcante.gvy.source.Utf16Column
import com.github.albertocavalcante.gvy.source.Utf16LineIndex
import com.github.albertocavalcante.gvy.source.Utf16Offset
import com.github.albertocavalcante.gvy.source.Utf16Position
import com.github.albertocavalcante.gvy.source.Utf16Span
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range

/** Display anchors only. A whitespace edit must still replace exactly the original whitespace. */
internal class TokenAnchors(private val text: String, existing: GroovyTokenIndex? = null) {
    private val tokens by lazy { existing ?: GroovyTokenIndex.build(text) }
    private val lines by lazy { Utf16LineIndex(text) }
    private val compiler by lazy { TextIndex(text) }

    fun declaration(position: SafePosition): Range? {
        val offset = compiler.compilerOffset(position) ?: return null
        return tokenRange(Line.ofZeroBased(lines.lineAt(offset.value)), offset)
    }

    fun formatting(rule: String?, reported: Range): Range {
        val edge = when (rule) {
            "Indentation" -> Edge.FIRST
            "TrailingWhitespace", "FileEndsWithoutNewline" -> Edge.LAST
            "ClassEndsWithBlankLine" -> Edge.CLOSING_BRACE
            else -> return reported
        }
        val number = reported.start.line
        val length = lines.lineLength(number) ?: return reported
        val line = Line.ofZeroBased(number)
        // No usable token on this row. Keep a point here instead of borrowing another line's token.
        return anchor(line, edge) ?: Utf16Position.of(line, Utf16Column.ofZeroBased(length)).let {
            Utf16Span.of(it, it).toRange()
        }
    }

    private enum class Edge { FIRST, LAST, CLOSING_BRACE }

    private fun anchor(line: Line, edge: Edge): Range? {
        val start = lines.lineStart(line.zeroBased)
        val end = start + checkNotNull(lines.lineLength(line)).zeroBased
        val indices = start until end
        val offset = when (edge) {
            Edge.FIRST -> indices.firstOrNull { !text[it].isWhitespace() }
            Edge.LAST -> indices.lastOrNull { !text[it].isWhitespace() }
            Edge.CLOSING_BRACE -> indices.lastOrNull { text[it] == '}' && tokens.isCodeAt(it) }
        }
        return offset?.let { tokenRange(line, Utf16Offset(it)) }
    }

    private fun tokenRange(line: Line, offset: Utf16Offset): Range? {
        val start = lines.lineStart(line.zeroBased)
        val end = start + checkNotNull(lines.lineLength(line)).zeroBased
        val token = tokens.tokenAt(offset) ?: return null
        // Never cut through a multiline literal or comment to make a single-line anchor.
        if (token.start < start || token.end > end || text[token.start].isWhitespace()) return null
        val first = Utf16Position.of(line, Utf16Column.ofZeroBased(token.start - start))
        val last = Utf16Position.of(line, Utf16Column.ofZeroBased(token.end - start))
        return Utf16Span.of(first, last).toRange()
    }
}

private fun Utf16Span.toRange(): Range = Range(start.toPosition(), endExclusive.toPosition())

private fun Utf16Position.toPosition(): Position = Position(line.zeroBased, column.zeroBased)
