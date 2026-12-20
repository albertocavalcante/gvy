// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.gvy.source.Utf16LineIndex

/** Finds the unique code occurrence of a class literal named in a CodeNarc violation. */
class DotClassRangeCalculator(private val source: String) {
    private val lines = Utf16LineIndex(source)
    private val tokens = GroovyTokenIndex.build(source)

    companion object {
        private val DOT_CLASS_LITERAL = Regex(
            """(?<![\p{javaJavaIdentifierPart}.])""" +
                """(?:\p{javaJavaIdentifierStart}\p{javaJavaIdentifierPart}*\.)+class""" +
                """(?!\p{javaJavaIdentifierPart})""",
        )
        private val MEMBER_OPERATORS = setOf(".@", ".&", "::")
    }

    /** An empty range reports the warning without offering an edit when location is ambiguous. */
    fun calculateRange(message: String, line: Int): Pair<Int, Int> {
        val literal = message.substringBefore(" can be rewritten as ", missingDelimiterValue = "")
        val lineLength = lines.lineLength(line)
        val name = literal.removeSuffix(".class")
        if (
            !DOT_CLASS_LITERAL.matches(literal) ||
            lineLength == null ||
            message != "$literal can be rewritten as $name"
        ) {
            return 0 to 0
        }

        val lineStart = lines.lineStart(line)
        val sourceLine = source.substring(lineStart, lineStart + lineLength)
        val match = DOT_CLASS_LITERAL.findAll(sourceLine).filter { candidate ->
            candidate.value == literal &&
                candidate.range.all { tokens.isCodeAt(lineStart + it) } &&
                !hasMemberPrefix(lineStart + candidate.range.first)
        }.singleOrNull() ?: return 0 to 0

        return match.range.first to match.range.last + 1
    }

    // Member selection can also have intervening whitespace or comments.
    private fun hasMemberPrefix(start: Int): Boolean {
        val previous = (start - 1 downTo 0).firstOrNull {
            !source[it].isWhitespace() && !tokens.isInComment(it)
        } ?: return false
        return source[previous] == '.' ||
            (previous > 0 && source.substring(previous - 1, previous + 1) in MEMBER_OPERATORS)
    }
}
