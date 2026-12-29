// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codeaction

import net.jqwik.api.Arbitraries
import net.jqwik.api.Arbitrary
import net.jqwik.api.ForAll
import net.jqwik.api.Property
import net.jqwik.api.Provide
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow

/**
 * Property-based tests for LintFixAction.
 * **Feature: codenarc-lint-fixes, Property 2: Source Filtering**
 * **Validates: Requirements 1.3**
 */
class LintFixActionPropertyTest {

    private val lintFixAction = LintFixAction()

    /**
     * Property test: Source Filtering
     * **Feature: codenarc-lint-fixes, Property 2: Source Filtering**
     * **Validates: Requirements 1.3**
     *
     * For any diagnostic with a source other than "CodeNarc" (case-insensitive),
     * the system should return empty list and not attempt to create a fix.
     */
    @Property(tries = 100)
    fun `property - non-CodeNarc diagnostics return empty actions`(
        @ForAll("nonCodeNarcSources") source: String,
    ): Boolean {
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "TrailingWhitespace",
            message = "Some message",
            source = source,
        )
        val content = "def x = 1   \n"

        val actions = lintFixAction.createLintFixActions(
            "file:///test.groovy",
            listOf(diagnostic),
            content,
        )

        // Non-CodeNarc diagnostics should not produce any actions
        return actions.isEmpty()
    }

    /**
     * Property test: Case-Insensitive Source Matching
     * **Feature: codenarc-lint-fixes, Property 2: Source Filtering**
     * **Validates: Requirements 1.3**
     *
     * CodeNarc source matching should be case-insensitive and process
     * diagnostics regardless of capitalization variations.
     */
    @Test
    fun `property - CodeNarc diagnostics with case variations are accepted`() {
        val uri = "file:///test.groovy"
        val content = "def x = 1   \n"
        val removal = TextEdit(Range(Position(0, 9), Position(0, 12)), "")
        var checked = 0

        for (source in listOf("CodeNarc", "codenarc", "CODENARC", "codeNarc", "CODEnarc", "cOdEnArC")) {
            val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
                code = "TrailingWhitespace",
                message = "Some message",
                source = source,
            )

            val actions = assertDoesNotThrow(source) {
                lintFixAction.createLintFixActions(uri, listOf(diagnostic), content)
            }

            assertEquals(1, actions.size, source)
            assertEquals(mapOf(uri to listOf(removal)), actions.single().edit?.changes, source)
            checked++
        }
        assertEquals(6, checked)
    }

    /**
     * Unit test: Null Source Diagnostics
     * **Feature: codenarc-lint-fixes, Property 2: Source Filtering**
     * **Validates: Requirements 1.3**
     *
     * Diagnostics with null source should be filtered out.
     */
    @Test
    fun `null source diagnostics return empty actions`() {
        val diagnostic = Diagnostic().apply {
            range = Range(Position(0, 0), Position(0, 10))
            message = "Some message"
            code = org.eclipse.lsp4j.jsonrpc.messages.Either.forLeft("TrailingWhitespace")
            severity = DiagnosticSeverity.Warning
            // source is null
        }
        val content = "def x = 1   \n"

        val actions = lintFixAction.createLintFixActions(
            "file:///test.groovy",
            listOf(diagnostic),
            content,
        )

        // Null source diagnostics should not produce any actions
        assertTrue(actions.isEmpty())
    }

    @Provide
    fun nonCodeNarcSources(): Arbitrary<String> {
        // Generate random strings that are NOT "CodeNarc" (case-insensitive)
        return Arbitraries.strings()
            .alpha()
            .ofMinLength(1)
            .ofMaxLength(20)
            .filter { !it.equals("CodeNarc", ignoreCase = true) }
    }
}
