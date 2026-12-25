// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.converters

import com.github.albertocavalcante.groovyparser.ast.SafePosition
import groovyjarjarantlr4.v4.runtime.CharStreams
import net.jqwik.api.ForAll
import net.jqwik.api.Property
import org.apache.groovy.parser.antlr4.GroovyLangLexer
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TokenAnchorsPropertyTest {
    @Property
    fun `each displayed line edge is its first or last lexer token or the reported range`(
        @ForAll crlf: Boolean,
        @ForAll tabs: Boolean,
        @ForAll finalBreak: Boolean,
    ) {
        val separator = if (crlf) "\r\n" else "\n"
        val prefix = if (tabs) "\t" else "  "
        val fixtures = listOf(
            "/fixtures/jenkins-shared-library/vars/deployApp.groovy",
            "/range-corpus/pipeline-parallel-list/parallelFromList.groovy",
            "/range-corpus/spock-gradle-build/build.gradle",
            "/range-corpus/spock-feature-methods/FeatureMethods.groovy",
        )
        for (file in fixtures) {
            val input = checkNotNull(javaClass.getResource(file)).readText()
            val body = input.trimEnd().lines().joinToString(separator)
            val source = "$prefix/* 😀 */ def value = '🚀'$separator$body" + if (finalBreak) separator else ""
            checkAnchors(source)
        }
    }

    private fun checkAnchors(source: String) {
        val lines = source.lines()
        val anchors = TokenAnchors(source)
        // Independent of GroovyTokenIndex and its absolute UTF-16 offset conversion.
        val expected = GroovyLangLexer(CharStreams.fromString(source)).allTokens
            // A rolled-back character is lexed again as part of the next token, so it is not a token of its own.
            .filter { it.type != GroovyLangLexer.RollBackOne && it.text.isNotBlank() && '\n' !in it.text }
            .map { token ->
                val line = token.line - 1
                val column = lines[line].offsetByCodePoints(0, token.charPositionInLine)
                Range(Position(line, column), Position(line, column + token.text.length))
            }.toSet()
        assertTrue(expected.isNotEmpty())
        lines.forEachIndexed { line, text ->
            val reported = Range(Position(line, 0), Position(line, text.length))
            val first = expected.singleOrNull {
                it.start.line == line && it.start.character == text.indexOfFirst { char -> !char.isWhitespace() }
            }
            // A string tail such as ` done"` starts with whitespace and is never an anchor.
            val last = expected.singleOrNull {
                it.start.line == line && it.end.character == text.trimEnd().length &&
                    !text[it.start.character].isWhitespace()
            }
            assertEquals(first ?: reported, anchors.formatting("Indentation", reported), "first token on $text")
            assertEquals(last ?: reported, anchors.formatting("TrailingWhitespace", reported), "last token on $text")
        }
        assertEquals(
            "def",
            lines.first().let { line ->
                val column = line.codePointCount(0, line.indexOf("def")) + 1
                val position = checkNotNull(SafePosition.fromAst(1, column).getOrNull())
                val range = checkNotNull(anchors.declaration(position))
                line.substring(range.start.character, range.end.character)
            },
        )
    }

    @Test
    fun `invalid compiler lines and blank rows never borrow a declaration`() {
        val anchors = TokenAnchors("class Demo {}\r\n\t\r\n")
        listOf(-1, 0, 2, 3, 4).forEach { line ->
            assertNull(SafePosition.fromAst(line, 1).getOrNull()?.let(anchors::declaration))
        }
    }

    @Test
    fun `a row ending in a string tail that starts with a space keeps the reported range`() {
        val row = "echo \"a ${'$'}{b} tail\"  "
        val reported = Range(Position(0, row.trimEnd().length), Position(0, row.length))
        assertEquals(reported, TokenAnchors(row).formatting("TrailingWhitespace", reported))
    }

    @Test
    fun `a row closing a string right after an interpolated name anchors on the quote`() {
        val row = "echo \"for ${'$'}version\""
        val reported = Range(Position(0, 0), Position(0, row.length))
        val quote = Range(Position(0, row.length - 1), Position(0, row.length))
        assertEquals(quote, TokenAnchors(row).formatting("TrailingWhitespace", reported))
    }

    @Test
    fun `a comment cannot steal the closing brace anchor`() {
        val point = Position(0, 0)
        val range = TokenAnchors("  } // }").formatting("ClassEndsWithBlankLine", Range(point, point))
        assertEquals(Range(Position(0, 2), Position(0, 3)), range)
    }
}
