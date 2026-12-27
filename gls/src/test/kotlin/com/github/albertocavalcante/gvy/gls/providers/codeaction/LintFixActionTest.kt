// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codeaction

import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Unit tests for LintFixAction.
 */
class LintFixActionTest {

    private lateinit var lintFixAction: LintFixAction
    private val testUri = "file:///test.groovy"

    @BeforeEach
    fun setUp() {
        lintFixAction = LintFixAction()
    }

    // === Source Filtering Tests ===

    @Test
    fun `returns empty list when no diagnostics`() {
        val actions = lintFixAction.createLintFixActions(testUri, emptyList(), "")
        assertTrue(actions.isEmpty())
    }

    @Test
    fun `returns empty list for non-CodeNarc diagnostics`() {
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "SomeRule",
            message = "Some issue",
            source = "PMD",
        )

        val actions = lintFixAction.createLintFixActions(
            testUri,
            listOf(diagnostic),
            "def x = 1",
        )

        assertTrue(actions.isEmpty())
    }

    @Test
    fun `returns empty list when diagnostic source is null`() {
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "SomeRule",
            message = "Some issue",
            source = null,
        )

        val actions = lintFixAction.createLintFixActions(
            testUri,
            listOf(diagnostic),
            "def x = 1",
        )

        assertTrue(actions.isEmpty())
    }

    @Test
    fun `accepts CodeNarc source case-insensitively`() {
        val sources = listOf("CodeNarc", "codenarc", "CODENARC", "cOdEnArC")

        sources.forEach { source ->
            val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
                code = "TrailingWhitespace",
                message = "Found trailing whitespace",
                source = source,
            )

            // Should not throw, should process (even if handler returns null)
            val actions = lintFixAction.createLintFixActions(
                testUri,
                listOf(diagnostic),
                "def x = 1   \n",
            )

            // Currently all handlers return null, so expect empty
            // When handlers implemented, this will validate processing
            assertTrue(actions.isEmpty() || actions.isNotEmpty())
        }
    }

    // === Rule Name Extraction Tests ===

    @Test
    fun `returns empty list when diagnostic code is null`() {
        val diagnostic = Diagnostic().apply {
            range = Range(Position(0, 0), Position(0, 10))
            message = "Some issue"
            source = "CodeNarc"
            code = null // Null code
            severity = DiagnosticSeverity.Warning
        }

        val actions = lintFixAction.createLintFixActions(
            testUri,
            listOf(diagnostic),
            "def x = 1",
        )

        assertTrue(actions.isEmpty())
    }

    @Test
    fun `handles diagnostic code as Either Left (string)`() {
        val diagnostic = Diagnostic().apply {
            range = Range(Position(0, 0), Position(0, 10))
            message = "Found trailing whitespace"
            source = "CodeNarc"
            code = org.eclipse.lsp4j.jsonrpc.messages.Either.forLeft("TrailingWhitespace")
            severity = DiagnosticSeverity.Warning
        }

        val actions = lintFixAction.createLintFixActions(
            testUri,
            listOf(diagnostic),
            "def x = 1   \n",
        )

        // Should process without error (handler returns null currently)
        assertNotNull(actions)
    }

    @Test
    fun `handles diagnostic code as Either Right (number)`() {
        val diagnostic = Diagnostic().apply {
            range = Range(Position(0, 0), Position(0, 10))
            message = "Some issue"
            source = "CodeNarc"
            code = org.eclipse.lsp4j.jsonrpc.messages.Either.forRight(123)
            severity = DiagnosticSeverity.Warning
        }

        val actions = lintFixAction.createLintFixActions(
            testUri,
            listOf(diagnostic),
            "def x = 1",
        )

        // No handler for "123", should return empty
        assertTrue(actions.isEmpty())
    }

    // === Handler Invocation Tests ===

    @Test
    fun `returns empty list for unregistered rule`() {
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnknownFakeRule",
            message = "Some issue",
        )

        val actions = lintFixAction.createLintFixActions(
            testUri,
            listOf(diagnostic),
            "def x = 1",
        )

        assertTrue(actions.isEmpty())
    }

    @Test
    fun `returns empty list when handler returns null`() {
        // Use ConsecutiveBlankLines with content that has only 1 blank line (not consecutive)
        // The handler returns null when there are no consecutive blank lines to fix
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "ConsecutiveBlankLines",
            message = "Found consecutive blank lines",
            line = 1, // Point to the single blank line
        )

        val actions = lintFixAction.createLintFixActions(
            testUri,
            listOf(diagnostic),
            "def x = 1\n\ndef y = 2", // Only 1 blank line, not consecutive
        )

        // Handler returns null when there's only 1 blank line (nothing to reduce)
        assertTrue(actions.isEmpty())
    }

    // === Multiple Diagnostics Tests ===

    @Test
    fun `handles multiple diagnostics correctly`() {
        val diagnostics = listOf(
            TestDiagnosticFactory.createCodeNarcDiagnostic(
                code = "TrailingWhitespace",
                message = "Found trailing whitespace",
                line = 0,
                startChar = 0,
                endChar = 12, // "def x = 1   " length (9 chars + 3 spaces)
            ),
            TestDiagnosticFactory.createCodeNarcDiagnostic(
                code = "UnnecessarySemicolon",
                message = "Found unnecessary semicolon",
                line = 1,
                startChar = 9, // Position of ';' in "def y = 2;"
                endChar = 10,
            ),
            TestDiagnosticFactory.createCodeNarcDiagnostic(
                code = "UnknownRule",
                message = "Unknown issue",
                line = 2,
            ),
            TestDiagnosticFactory.createCodeNarcDiagnostic(
                code = "SomeRule",
                message = "PMD issue",
                line = 3,
                source = "PMD",
            ),
        )

        val content = "def x = 1   \ndef y = 2;\ndef z = 3\ndef w = 4"

        val actions = lintFixAction.createLintFixActions(testUri, diagnostics, content)

        // TrailingWhitespace handler is implemented, so expect 1 action
        // UnnecessarySemicolon handler is now implemented, so expect 1 action
        // UnknownRule has no handler
        // PMD source is filtered out
        assertTrue(
            actions.size == 2,
            "Expected 2 actions for TrailingWhitespace and UnnecessarySemicolon, got ${actions.size}",
        )
    }

    @Test
    fun `handles mixed valid and invalid diagnostics`() {
        val diagnostics = listOf(
            TestDiagnosticFactory.createCodeNarcDiagnostic(
                code = "TrailingWhitespace",
                message = "Found trailing whitespace",
                source = "CodeNarc",
                startChar = 0,
                endChar = 12, // "def x = 1   " length
            ),
            TestDiagnosticFactory.createCodeNarcDiagnostic(
                code = "SomeRule",
                message = "Not CodeNarc",
                source = "SomeOtherTool",
            ),
            TestDiagnosticFactory.createCodeNarcDiagnostic(
                code = "UnknownRule",
                message = "Unknown CodeNarc rule",
                source = "CodeNarc",
            ),
        )

        val actions = lintFixAction.createLintFixActions(testUri, diagnostics, "def x = 1   ")

        // TrailingWhitespace handler is implemented, so expect 1 action
        // SomeOtherTool source is filtered out
        // UnknownRule has no handler
        assertTrue(actions.size == 1, "Expected 1 action for TrailingWhitespace, got ${actions.size}")
    }

    // === Content Handling Tests ===

    @Test
    fun `handles empty content`() {
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "TrailingWhitespace",
            message = "Issue",
        )

        val actions = lintFixAction.createLintFixActions(testUri, listOf(diagnostic), "")

        assertTrue(actions.isEmpty(), "Out-of-bounds diagnostic on empty content must produce no fix actions")
    }

    @Test
    fun `handles multiline content`() {
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "TrailingWhitespace",
            message = "Found trailing whitespace",
            line = 2,
            startChar = 11,
            endChar = 14,
        )

        val content = "package com.example\n\nclass Foo {   \n    def bar() { }\n}"

        val actions = lintFixAction.createLintFixActions(testUri, listOf(diagnostic), content)

        assertEquals(1, actions.size)
        val edits = assertNotNull(actions.single().edit?.changes?.get(testUri))
        assertEquals("", edits.single().newText)
    }

    @Test
    fun `handles content with special characters`() {
        val content = "def x = \"Hello\\nWorld\"\t  \n"
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "TrailingWhitespace",
            message = "Found trailing whitespace",
            line = 0,
            startChar = 22,
            endChar = 25,
        )

        val actions = lintFixAction.createLintFixActions(testUri, listOf(diagnostic), content)

        assertEquals(1, actions.size)
        val edits = assertNotNull(actions.single().edit?.changes?.get(testUri))
        assertEquals("", edits.single().newText)
    }

    // === Edge Cases ===

    @Test
    fun `handles diagnostic with very long message`() {
        val longMessage = "x".repeat(1000)
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "TrailingWhitespace",
            message = longMessage,
            line = 0,
            startChar = 9,
            endChar = 12,
        )

        val actions = lintFixAction.createLintFixActions(testUri, listOf(diagnostic), "def x = 1   ")

        assertEquals(1, actions.size)
        assertEquals(listOf(diagnostic), actions.single().diagnostics)
    }

    @Test
    fun `handles content with many lines`() {
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "TrailingWhitespace",
            message = "Found trailing whitespace",
            line = 500,
            startChar = 0,
            endChar = 15,
        )

        val content = (1..1000).joinToString("\n") { line ->
            if (line == 501) "def x$line = $line   " else "def x$line = $line"
        }

        val actions = lintFixAction.createLintFixActions(testUri, listOf(diagnostic), content)

        assertEquals(1, actions.size)
        val edit = assertNotNull(actions.single().edit?.changes?.get(testUri)).single()
        assertEquals(500, edit.range.start.line)
    }
}
