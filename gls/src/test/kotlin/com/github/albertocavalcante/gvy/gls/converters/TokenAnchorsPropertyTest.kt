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
    fun `each displayed line edge is a complete lexer token or an empty point`(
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
            .filter { it.text.isNotBlank() && '\n' !in it.text }
            .map { token ->
                val line = token.line - 1
                val column = lines[line].offsetByCodePoints(0, token.charPositionInLine)
                Range(Position(line, column), Position(line, column + token.text.length))
            }.toSet()
        assertTrue(expected.isNotEmpty())
        lines.forEachIndexed { line, text ->
            val point = Position(line, 0)
            val start = anchors.formatting("Indentation", Range(point, point))
            val end = anchors.formatting("TrailingWhitespace", Range(point, point))
            for (range in listOf(start, end)) {
                assertEquals(line, range.start.line)
                assertEquals(line, range.end.line)
                assertTrue(range.start.character in 0..range.end.character)
                assertTrue(range.end.character <= text.length)
                if (range.start == range.end) {
                    assertEquals(text.length, range.start.character)
                } else {
                    assertTrue(!text[range.start.character].isWhitespace(), "$range on $text")
                    assertTrue(range in expected, "$range on $text")
                }
            }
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
    fun `a comment cannot steal the closing brace anchor`() {
        val point = Position(0, 0)
        val range = TokenAnchors("  } // }").formatting("ClassEndsWithBlankLine", Range(point, point))
        assertEquals(Range(Position(0, 2), Position(0, 3)), range)
    }
}
