// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codeaction.handlers

import com.github.albertocavalcante.gvy.gls.providers.codeaction.FixContext
import com.github.albertocavalcante.gvy.gls.providers.codeaction.FixHandlerRegistry
import com.github.albertocavalcante.gvy.gls.providers.codeaction.TestDiagnosticFactory
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Safety and boundary tests for UnnecessaryGetter and UnnecessaryGString fix handlers.
 */
class ConventionFixHandlersSafetyTest {

    private val getterHandler = requireNotNull(FixHandlerRegistry.getHandler("UnnecessaryGetter"))
    private val gstringHandler = requireNotNull(FixHandlerRegistry.getHandler("UnnecessaryGString"))

    @Test
    fun `getter handler returns null on stale or out-of-bounds ranges`() {
        val content = "obj.getName()"
        val staleRanges = listOf(
            Range(Position(-1, 0), Position(-1, 5)),
            Range(Position(5, 0), Position(5, 5)),
            Range(Position(0, -1), Position(0, 5)),
            Range(Position(0, 4), Position(0, 50)),
            Range(Position(0, 10), Position(0, 4)),
            Range(Position(0, 4), Position(0, 4)),
            Range(Position(0, 4), Position(1, 2)),
        )

        for (range in staleRanges) {
            val context = createContext("UnnecessaryGetter", content, range)
            assertNull(getterHandler(context), "Expected null for range $range")
        }
    }

    @Test
    fun `gstring handler returns null on stale or out-of-bounds ranges`() {
        val content = "def s = \"hello\""
        val staleRanges = listOf(
            Range(Position(-1, 0), Position(-1, 5)),
            Range(Position(3, 0), Position(3, 5)),
            Range(Position(0, -1), Position(0, 5)),
            Range(Position(0, 8), Position(0, 50)),
            Range(Position(0, 12), Position(0, 8)),
            Range(Position(0, 8), Position(0, 8)),
            Range(Position(0, 8), Position(1, 1)),
        )

        for (range in staleRanges) {
            val context = createContext("UnnecessaryGString", content, range)
            assertNull(gstringHandler(context), "Expected null for range $range")
        }
    }

    @Test
    fun `gstring handler declines single-line triple-double-quoted strings`() {
        val tripleCases = listOf(
            Triple("def s = \"\"\"hello\"\"\"", 8, 19),
            Triple("def s = \"\"\"\"\"\"", 8, 14),
            Triple("def s = \"\"\"", 8, 11),
            // Interior slice of a triple-quoted string must also be declined.
            Triple("def s = \"\"\"hello\"\"\"", 10, 17),
        )

        for ((content, start, end) in tripleCases) {
            val edit = invokeGString(content, start, end)
            assertNull(edit, "Expected null for triple-quoted case: $content [$start, $end)")
        }
    }

    @Test
    fun `gstring handler declines spans covering multiple strings or unterminated escapes`() {
        val unsafeCases = listOf(
            "def s = \"a\" + \"b\"" to (8 to 17),
            "def s = \"hello\\\"" to (8 to 16),
        )

        for ((content, span) in unsafeCases) {
            val edit = invokeGString(content, span.first, span.second)
            assertNull(edit, "Expected null for unsafe span: $content")
        }
    }

    @Test
    fun `gstring handler declines escapes invalid in single-quoted Groovy strings`() {
        val unsafeStrings = listOf(
            "\"cost \\\$5\"",
            "\"\\\$foo\"",
            "\"say \\\"hi\\\"\"",
            "\"say \\\\\\\"hi\\\\\\\"\"",
            "\"hello \\\\'\"",
        )

        for (literal in unsafeStrings) {
            val content = "def s = $literal"
            val edit = invokeGString(content, 8, content.length)
            assertNull(edit, "Expected null for $literal")
        }
    }

    @Test
    fun `gstring handler declines unescaped GString interpolations`() {
        val interpolatedStrings = listOf(
            "\"\$foo\"",
            "\"\${foo}\"",
            "\"\\\\\$foo\"",
            "\"hello \${1 + 1}\"",
        )

        for (literal in interpolatedStrings) {
            val content = "def s = $literal"
            val edit = invokeGString(content, 8, content.length)
            assertNull(edit, "Expected null for interpolated string $literal")
        }
    }

    @Test
    fun `gstring handler converts strings with valid single-quoted escape sequences`() {
        val safeCases = listOf(
            "\"hello \\\\\"" to "'hello \\\\'",
            "\"\\\\\$\"" to "'\\\\\$'",
            "\"\\\\\$5\"" to "'\\\\\$5'",
            "\"it\\'s\"" to "'it\\'s'",
            "\"\$100\"" to "'\$100'",
        )

        for ((literal, expected) in safeCases) {
            val content = "def s = $literal"
            val edit = invokeGString(content, 8, content.length)
            assertNotNull(edit, "Expected conversion for $literal")
            assertEquals(expected, edit?.newText, "Unexpected rewrite for $literal")
        }
    }

    private fun invokeGString(content: String, startChar: Int, endChar: Int) = gstringHandler(
        createContext("UnnecessaryGString", content, Range(Position(0, startChar), Position(0, endChar))),
    )

    private fun createContext(rule: String, content: String, range: Range): FixContext {
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = rule,
            message = "Violation for $rule",
            line = 0,
            startChar = 0,
            endChar = 0,
        ).apply {
            this.range = range
        }
        return FixContext(diagnostic, content, content.lines(), "file:///test.groovy")
    }
}
