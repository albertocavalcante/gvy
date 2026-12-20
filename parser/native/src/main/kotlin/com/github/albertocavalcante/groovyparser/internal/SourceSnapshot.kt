// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.internal

import com.github.albertocavalcante.gvy.source.Utf16LineIndex
import com.github.albertocavalcante.nativeapi.ParserPosition
import com.github.albertocavalcante.nativeapi.ParserRange

/** Coordinates in Groovy exceptions count code points; document coordinates count UTF-16 units. */
internal class SourceSnapshot(val text: String) {
    // Compiler lines advance only at LF; editor lines also advance at bare CR.
    private val compilerLineStarts = buildList {
        add(0)
        text.forEachIndexed { index, char -> if (char == '\n') add(index + 1) }
    }
    private val editorLines = Utf16LineIndex(text)

    fun compilerOffsetOrNull(line: Int, column: Int): Int? {
        if (line !in 1..compilerLineStarts.size || column < 1) return null
        val start = compilerLineStarts[line - 1]
        val count = text.codePointCount(start, lineEnd(start))
        if (column - 1 > count) return null
        return text.offsetByCodePoints(start, column - 1)
    }

    fun compilerOffset(line: Int, column: Int): Int {
        val start = compilerLineStarts[(line - 1).coerceIn(0, compilerLineStarts.lastIndex)]
        val end = lineEnd(start)
        val count = text.codePointCount(start, end)
        return text.offsetByCodePoints(start, (column - 1).coerceIn(0, count))
    }

    fun position(offset: Int): ParserPosition {
        val bounded = offset.coerceIn(0, text.length)
        val line = editorLines.lineAt(bounded)
        val character = bounded - editorLines.lineStart(line)
        return ParserPosition(line, character.coerceAtMost(checkNotNull(editorLines.lineLength(line))))
    }

    fun range(start: Int, end: Int): ParserRange = ParserRange(position(start), position(end))

    private fun lineEnd(start: Int): Int {
        val newline = text.indexOf('\n', start)
        if (newline < 0) return text.length
        return if (newline > start && text[newline - 1] == '\r') newline - 1 else newline
    }
}
