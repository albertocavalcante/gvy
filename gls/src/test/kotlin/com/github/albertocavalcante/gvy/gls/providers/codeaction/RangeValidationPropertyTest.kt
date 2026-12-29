// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

@file:Suppress("ktlint:standard:function-naming")

package com.github.albertocavalcante.gvy.gls.providers.codeaction

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.slf4j.LoggerFactory

/**
 * Tests for range bounds validation in LintFixAction.
 *
 * **Feature: codenarc-lint-fixes, Property 11: Range Bounds Validation**
 * **Validates: Requirements 5.2, 5.3**
 */
class RangeValidationPropertyTest {

    private val lintFixAction = LintFixAction()
    private val testUri = "file:///test.groovy"
    private val rules = listOf("TrailingWhitespace", "UnnecessarySemicolon", "ConsecutiveBlankLines", "UnusedImport")

    // The rejection tests make thousands of calls that each log a warning, which would bury the test output,
    // so every test in this class runs with those warnings muted.
    private val rejectionLog = LoggerFactory.getLogger(LintFixAction::class.java) as Logger
    private var previousLevel: Level? = null

    @BeforeEach
    fun muteRejectionWarnings() {
        previousLevel = rejectionLog.level
        rejectionLog.level = Level.ERROR
    }

    @AfterEach
    fun restoreLogLevel() {
        rejectionLog.level = previousLevel
    }

    /**
     * Out-of-bounds line numbers return null without exception.
     *
     * **Feature: codenarc-lint-fixes, Property 11: Range Bounds Validation**
     * **Validates: Requirements 5.2, 5.3**
     *
     * For any diagnostic with a line number exceeding the source line count,
     * the system should return null (empty list) without throwing an exception.
     */
    @Test
    fun `property - out of bounds line numbers return empty actions without exception`() {
        val contents = listOf(
            "",
            "def x = 1",
            "def x = 1\ndef y = 2",
            "def x = 1\ndef y = 2\ndef z = 3",
        )
        var checked = 0

        for (content in contents) {
            val lineCount = content.lines().size
            // Offset 0 is line == lineCount, the first line past the end.
            for (offset in 0..100) {
                for (ruleName in rules) {
                    assertNoActions(content, lineCount + offset, ruleName)
                    checked++
                }
            }
        }
        assertEquals(1_616, checked)
    }

    /**
     * Negative line numbers return null without exception.
     *
     * **Feature: codenarc-lint-fixes, Property 11: Range Bounds Validation**
     * **Validates: Requirements 5.2, 5.3**
     *
     * For any diagnostic with a negative line number,
     * the system should return null (empty list) without throwing an exception.
     */
    @Test
    fun `property - negative line numbers return empty actions without exception`() {
        val contents = listOf(
            "def x = 1",
            "def x = 1\ndef y = 2",
            "def x = 1\ndef y = 2\ndef z = 3",
        )
        var checked = 0

        for (content in contents) {
            for (line in -1000..-1) {
                for (ruleName in rules) {
                    assertNoActions(content, line, ruleName)
                    checked++
                }
            }
        }
        assertEquals(12_000, checked)
    }

    /**
     * Valid line numbers within bounds are processed.
     *
     * **Feature: codenarc-lint-fixes, Property 11: Range Bounds Validation**
     * **Validates: Requirements 5.2, 5.3**
     *
     * For any diagnostic with a valid line number within bounds,
     * the system should offer exactly the edit that removes that line's trailing whitespace.
     */
    @Test
    fun `property - valid line numbers within bounds do not throw exceptions`() {
        val source = listOf("def x = 1   ", "def y = 2   ", "def z = 3   ")
        var checked = 0

        for (lineCount in 1..source.size) {
            val content = source.take(lineCount).joinToString("\n")
            for (line in 0 until lineCount) {
                val case = "line $line of $lineCount"
                val diagnostic = createDiagnosticWithLine("TrailingWhitespace", line)

                val actions = assertDoesNotThrow(case) {
                    lintFixAction.createLintFixActions(testUri, listOf(diagnostic), content)
                }

                assertEquals(1, actions.size, case)
                val removal = TextEdit(Range(Position(line, 9), Position(line, 12)), "")
                assertEquals(mapOf(testUri to listOf(removal)), actions.single().edit?.changes, case)
                checked++
            }
        }
        assertEquals(6, checked)
    }

    @Test
    fun `an end line past the last line returns empty actions`() {
        // The start line is valid, so only the end line check can reject this range.
        assertNoActionsForLines(startLine = 0, endLine = 2)
    }

    @Test
    fun `a start line before the first line returns empty actions`() {
        // The end line is valid, so only the start line check can reject this range.
        assertNoActionsForLines(startLine = -1, endLine = 0)
    }

    // === Helper Methods ===

    private fun assertNoActionsForLines(startLine: Int, endLine: Int) {
        val content = "def x = 1   \ndef y = 2   "
        val diagnostic = createDiagnosticWithLine("TrailingWhitespace", startLine)
        diagnostic.range.end.line = endLine
        val case = "lines $startLine to $endLine"

        val actions = assertDoesNotThrow(case) {
            lintFixAction.createLintFixActions(testUri, listOf(diagnostic), content)
        }

        assertTrue(actions.isEmpty(), case)
    }

    private fun assertNoActions(content: String, line: Int, ruleName: String) {
        val case = "$ruleName, line $line, content ${content.lines()}"
        val diagnostic = createDiagnosticWithLine(ruleName, line)

        val actions = assertDoesNotThrow(case) {
            lintFixAction.createLintFixActions(testUri, listOf(diagnostic), content)
        }

        assertTrue(actions.isEmpty(), case)
    }

    private fun createDiagnosticWithLine(
        ruleName: String,
        line: Int,
        startChar: Int = 0,
        endChar: Int = 10,
    ): Diagnostic = Diagnostic().apply {
        range = Range(Position(line, startChar), Position(line, endChar))
        message = "Test diagnostic for $ruleName"
        source = "CodeNarc"
        code = org.eclipse.lsp4j.jsonrpc.messages.Either.forLeft(ruleName)
        severity = DiagnosticSeverity.Warning
    }
}
