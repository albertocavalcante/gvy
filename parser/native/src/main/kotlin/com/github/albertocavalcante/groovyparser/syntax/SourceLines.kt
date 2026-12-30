// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.syntax

/** Inclusive start and exclusive end, in Groovy's 1-based line and column numbers (UTF-16 columns). */
internal data class SourceRange(
    val startLine: Int,
    val startColumn: Int,
    val endLine: Int,
    val endColumn: Int,
)

/**
 * Converts UTF-16 offsets to 1-based lines and UTF-16 columns, and Groovy's AST positions to the same.
 *
 * Lines end at `\n` only, as in Groovy's lexer: a `\r\n` ends a line and a bare `\r` does not. Groovy counts columns
 * in code points, so a position after an emoji differs from its UTF-16 column; [fromGroovy] converts.
 */
internal class SourceLines(private val source: String) {
    private val lineStarts: IntArray = buildList {
        add(0)
        var i = 0
        while (i < source.length) {
            val c = source[i]
            if (c == '\n') add(i + 1)
            i++
        }
    }.toIntArray()

    /** A 1-based line and column; the column counts UTF-16 code units. */
    data class LineColumn(val line: Int, val column: Int)

    fun at(offset: Int): LineColumn {
        val index = lineStarts.binarySearch(offset).let { if (it >= 0) it else -it - 2 }
        return LineColumn(index + 1, offset - lineStarts[index] + 1)
    }

    /** The range of the UTF-16 offsets `[start, end)`. */
    fun range(start: Int, end: Int): SourceRange {
        val from = at(start)
        val to = at(end)
        return SourceRange(from.line, from.column, to.line, to.column)
    }

    /** A Groovy node position (1-based line, 1-based code point column) as a UTF-16 position. */
    fun fromGroovy(line: Int, column: Int): LineColumn {
        val lineStart = lineStarts.getOrNull(line - 1) ?: return LineColumn(line, column)
        var offset = lineStart
        var remaining = column - 1
        while (remaining > 0 && offset < source.length) {
            offset += Character.charCount(source.codePointAt(offset))
            remaining--
        }
        return LineColumn(line, offset - lineStart + 1 + remaining)
    }

    /** The range of a Groovy node, converted with [fromGroovy]. */
    fun groovyRange(startLine: Int, startColumn: Int, endLine: Int, endColumn: Int): SourceRange {
        val from = fromGroovy(startLine, startColumn)
        val to = fromGroovy(endLine, endColumn)
        return SourceRange(from.line, from.column, to.line, to.column)
    }

    /** The UTF-16 offset of a Groovy node position (code point column), or `null` when it is outside the source. */
    fun offsetOfGroovy(line: Int, column: Int): Int? {
        if (line < 1 || column < 1 || line > lineStarts.size) return null
        val utf16 = fromGroovy(line, column)
        return offsetOf(utf16.line, utf16.column)
    }

    /** The offset of a 1-based line and column, or `null` when it is outside the source. */
    fun offsetOf(line: Int, column: Int): Int? {
        if (line < 1 || column < 1 || line > lineStarts.size) return null
        val offset = lineStarts[line - 1] + column - 1
        return offset.takeIf { it <= source.length }
    }
}
