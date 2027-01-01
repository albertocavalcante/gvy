// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codeaction.handlers

import com.github.albertocavalcante.gvy.gls.providers.codeaction.FixContext
import com.github.albertocavalcante.gvy.gls.providers.codeaction.FixHandlerRegistry
import com.github.albertocavalcante.gvy.gls.providers.codeaction.TestDiagnosticFactory
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import kotlin.test.assertNotNull

/**
 * Tests for inline whitespace and semicolon fix handlers: TrailingWhitespace and UnnecessarySemicolon.
 */
class WhitespaceFixHandlersTest {

    // ========================================================================
    // Property Tests for TrailingWhitespace
    // ========================================================================

    /**
     * Property test: Trailing Whitespace Removal
     * **Feature: codenarc-lint-fixes, Property 3: Trailing Whitespace Removal**
     * **Validates: Requirements 2.1**
     *
     * For any line containing trailing whitespace characters, applying the TrailingWhitespace fix
     * should result in a TextEdit that removes only the trailing whitespace (minimal edit).
     */
    @Test
    fun `property - trailing whitespace removal produces minimal edit`() {
        var checked = 0
        for (line in linesWithTrailingWhitespace) {
            // Minimal edit: newText should be empty (we're deleting, not replacing)
            assertEquals("", whitespaceEditFor("TrailingWhitespace", line).newText, quotedWhitespace(line))
            checked++
        }
        assertEquals(56, checked)
    }

    /**
     * Property test: Trailing Whitespace Range Correctness
     * **Feature: codenarc-lint-fixes, Property 3: Trailing Whitespace Removal**
     * **Validates: Requirements 2.1**
     *
     * The TextEdit range should cover only the trailing whitespace portion (minimal edit).
     */
    @Test
    fun `property - trailing whitespace fix range covers only whitespace`() {
        var checked = 0
        for (line in linesWithTrailingWhitespace) {
            val expected = Range(Position(0, line.trimEnd().length), Position(0, line.length))
            assertEquals(expected, whitespaceEditFor("TrailingWhitespace", line).range, quotedWhitespace(line))
            checked++
        }
        assertEquals(56, checked)
    }

    private val linesWithTrailingWhitespace: List<String> = run {
        // Generate lines with various trailing whitespace patterns
        val codeContent = listOf(
            "def x = 1",
            "println 'hello'",
            "class Foo",
            "int value = 42",
            "return result",
            "if (condition)",
            "for (item in list)",
        )
        val trailingWhitespace = listOf(
            " ",
            "  ",
            "   ",
            "\t",
            "\t\t",
            " \t",
            "\t ",
            "    ",
        )
        codeContent.flatMap { code -> trailingWhitespace.map { ws -> code + ws } }
    }

    // ========================================================================
    // Unit Tests for TrailingWhitespace
    // ========================================================================

    @Test
    fun `trailing whitespace handler removes spaces from end of line`() {
        val content = "def x = 1   "
        val lines = content.lines()
        val trimmedLength = content.trimEnd().length // 9
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "TrailingWhitespace",
            message = "Line has trailing whitespace",
            line = 0,
            startChar = 0,
            endChar = content.length,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("TrailingWhitespace"),
            "TrailingWhitespace handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        // Minimal edit: delete trailing whitespace only
        assertEquals("", textEdit.newText, "newText should be empty for deletion")
        assertEquals(
            Range(Position(0, trimmedLength), Position(0, content.length)),
            textEdit.range,
            "Range should cover only trailing whitespace",
        )
    }

    @Test
    fun `trailing whitespace handler removes tabs from end of line`() {
        val content = "def x = 1\t\t"
        val lines = content.lines()
        val trimmedLength = content.trimEnd().length
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "TrailingWhitespace",
            message = "Line has trailing whitespace",
            line = 0,
            startChar = 0,
            endChar = content.length,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("TrailingWhitespace"),
            "TrailingWhitespace handler should be registered",
        )
        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        assertEquals("", textEdit.newText, "newText should be empty for deletion")
        assertEquals(trimmedLength, textEdit.range.start.character, "Range should start after trimmed content")
    }

    @Test
    fun `trailing whitespace handler handles line with only whitespace`() {
        val content = "   "
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "TrailingWhitespace",
            message = "Line has trailing whitespace",
            line = 0,
            startChar = 0,
            endChar = content.length,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("TrailingWhitespace"),
            "TrailingWhitespace handler should be registered",
        )
        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(
            handler(context),
            "Handler should return a TextEdit for whitespace-only lines",
        )

        // For whitespace-only lines, range starts at 0 (trimmed length is 0)
        assertEquals("", textEdit.newText, "newText should be empty for deletion")
        assertEquals(0, textEdit.range.start.character, "Range should start at 0 for whitespace-only line")
        assertEquals(content.length, textEdit.range.end.character, "Range should end at line length")
    }

    @Test
    fun `trailing whitespace handler handles mixed spaces and tabs`() {
        val content = "println 'test' \t \t"
        val lines = content.lines()
        val trimmedLength = content.trimEnd().length
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "TrailingWhitespace",
            message = "Line has trailing whitespace",
            line = 0,
            startChar = 0,
            endChar = content.length,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("TrailingWhitespace"),
            "TrailingWhitespace handler should be registered",
        )
        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        assertEquals("", textEdit.newText, "newText should be empty for deletion")
        assertEquals(trimmedLength, textEdit.range.start.character, "Range should start after trimmed content")
    }

    @Test
    fun `trailing whitespace handler returns null for out of bounds line`() {
        val content = "def x = 1"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "TrailingWhitespace",
            message = "Line has trailing whitespace",
            line = 5, // Out of bounds
            startChar = 0,
            endChar = 10,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("TrailingWhitespace"),
            "TrailingWhitespace handler should be registered",
        )
        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler(context)

        assertNull(textEdit, "Handler should return null for out of bounds line")
    }

    @Test
    fun `trailing whitespace handler handles multiline content`() {
        val content = "def x = 1\ndef y = 2   \ndef z = 3"
        val lines = content.lines()
        val line1 = lines[1] // "def y = 2   "
        val trimmedLength = line1.trimEnd().length
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "TrailingWhitespace",
            message = "Line has trailing whitespace",
            line = 1, // Second line has trailing whitespace
            startChar = 0,
            endChar = line1.length,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("TrailingWhitespace"),
            "TrailingWhitespace handler should be registered",
        )
        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        assertEquals("", textEdit.newText, "newText should be empty for deletion")
        assertEquals(1, textEdit.range.start.line, "Range should be on line 1")
        assertEquals(trimmedLength, textEdit.range.start.character, "Range should start after trimmed content")
        assertEquals(line1.length, textEdit.range.end.character, "Range should end at line length")
    }

    @Test
    fun `trailing whitespace handler returns null for line without trailing whitespace`() {
        val content = "def x = 1"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "TrailingWhitespace",
            message = "Line has trailing whitespace",
            line = 0,
            startChar = 0,
            endChar = content.length,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("TrailingWhitespace"),
            "TrailingWhitespace handler should be registered",
        )
        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler(context)

        assertNull(textEdit, "Handler should return null when no trailing whitespace exists")
    }

    // ========================================================================
    // Property Tests for UnnecessarySemicolon
    // ========================================================================

    /**
     * Property test: Semicolon Removal
     * **Feature: codenarc-lint-fixes, Property 4: Semicolon Removal**
     * **Validates: Requirements 2.2**
     *
     * For any statement ending with an unnecessary semicolon, applying the UnnecessarySemicolon fix
     * should result in a statement that does not end with a semicolon (before any trailing whitespace).
     */
    @Test
    fun `property - semicolon removal removes only the semicolon`() {
        val statements = listOf(
            "def x = 1",
            "println 'hello'",
            "int value = 42",
            "return result",
            "x++",
            "list.add(item)",
            "map.put(key, value)",
        )
        var checked = 0
        for (content in statements.map { "$it;" }) {
            val semicolon = content.length - 1
            val expected = TextEdit(Range(Position(0, semicolon), Position(0, semicolon + 1)), "")
            assertEquals(expected, whitespaceEditFor("UnnecessarySemicolon", content), quotedWhitespace(content))
            checked++
        }
        assertEquals(7, checked)
    }

    /**
     * Property test: Semicolon Removal Preserves Trailing Whitespace
     * **Feature: codenarc-lint-fixes, Property 4: Semicolon Removal**
     * **Validates: Requirements 2.2**
     *
     * The fix should only remove the semicolon, preserving any trailing whitespace after it.
     */
    @Test
    fun `property - semicolon removal preserves trailing whitespace`() {
        val statements = listOf("def x = 1", "println 'hello'", "int value = 42", "return result", "x++")
        var checked = 0
        for (statement in statements) {
            for (whitespace in listOf(" ", "  ", "\t", "   ")) {
                val content = "$statement;$whitespace"
                // The range should only cover the semicolon, not the trailing whitespace
                val semicolon = statement.length
                val expected = TextEdit(Range(Position(0, semicolon), Position(0, semicolon + 1)), "")
                assertEquals(expected, whitespaceEditFor("UnnecessarySemicolon", content), quotedWhitespace(content))
                checked++
            }
        }
        assertEquals(20, checked)
    }

    // ========================================================================
    // Unit Tests for UnnecessarySemicolon
    // ========================================================================

    @Test
    fun `semicolon handler removes semicolon from end of statement`() {
        val content = "def x = 1;"
        val lines = content.lines()
        val semicolonIndex = content.length - 1 // Position of ';'
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessarySemicolon",
            message = "Unnecessary semicolon",
            line = 0,
            startChar = semicolonIndex,
            endChar = semicolonIndex + 1,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("UnnecessarySemicolon"),
            "UnnecessarySemicolon handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        assertEquals("", textEdit.newText, "newText should be empty for deletion")
        assertEquals(
            Range(Position(0, semicolonIndex), Position(0, semicolonIndex + 1)),
            textEdit.range,
            "Range should cover only the semicolon",
        )
    }

    @Test
    fun `semicolon handler preserves trailing whitespace`() {
        val content = "def x = 1;  "
        val lines = content.lines()
        val semicolonIndex = 9 // Position of ';' (after "def x = 1")
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessarySemicolon",
            message = "Unnecessary semicolon",
            line = 0,
            startChar = semicolonIndex,
            endChar = semicolonIndex + 1,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("UnnecessarySemicolon"),
            "UnnecessarySemicolon handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        assertEquals("", textEdit.newText, "newText should be empty for deletion")
        // Range should only cover the semicolon, not the trailing whitespace
        assertEquals(
            Range(Position(0, semicolonIndex), Position(0, semicolonIndex + 1)),
            textEdit.range,
            "Range should cover only the semicolon, preserving trailing whitespace",
        )
    }

    @Test
    fun `semicolon handler returns null for out of bounds line`() {
        val content = "def x = 1;"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessarySemicolon",
            message = "Unnecessary semicolon",
            line = 5, // Out of bounds
            startChar = 9,
            endChar = 10,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("UnnecessarySemicolon"),
            "UnnecessarySemicolon handler should be registered",
        )
        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler(context)

        assertNull(textEdit, "Handler should return null for out of bounds line")
    }

    @Test
    fun `semicolon handler handles multiline content`() {
        val content = "def x = 1\ndef y = 2;\ndef z = 3"
        val lines = content.lines()
        val line1 = lines[1] // "def y = 2;"
        val semicolonIndex = line1.length - 1
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessarySemicolon",
            message = "Unnecessary semicolon",
            line = 1, // Second line has the semicolon
            startChar = semicolonIndex,
            endChar = semicolonIndex + 1,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("UnnecessarySemicolon"),
            "UnnecessarySemicolon handler should be registered",
        )
        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        assertEquals("", textEdit.newText, "newText should be empty for deletion")
        assertEquals(1, textEdit.range.start.line, "Range should be on line 1")
        assertEquals(semicolonIndex, textEdit.range.start.character, "Range should start at semicolon")
        assertEquals(semicolonIndex + 1, textEdit.range.end.character, "Range should end after semicolon")
    }

    @Test
    fun `trailing whitespace handler refuses edits inside multi-line string literals`() {
        val cases = listOf(
            "def s = '''a   \nb'''",
            "def s = \"\"\"a   \nb\"\"\"",
            "def s = \"\"\"a \${x}   \nb\"\"\"",
            "def s = /a   \nb/",
            "def s = \$/a   \nb/\$",
            "def s = '''unclosed   \nb",
        )
        for (content in cases) {
            assertNull(
                runWhitespaceHandler("TrailingWhitespace", content, 0),
                "TrailingWhitespace must not mutate multi-line string literal: $content",
            )
        }

        val outside = "def s = 'a'   \ndef y = 1"
        val edit = assertNotNull(runWhitespaceHandler("TrailingWhitespace", outside, 0))
        assertEquals(Range(Position(0, 11), Position(0, 14)), edit.range)
        assertEquals("", edit.newText)
    }
}

internal fun quotedWhitespace(content: String) = "'${content.replace("\t", "\\t")}'"

/** Runs the handler for [rule] on [content] and requires an edit. */
internal fun whitespaceEditFor(rule: String, content: String, line: Int = 0): TextEdit {
    val case = quotedWhitespace(content)
    return assertNotNull(assertDoesNotThrow(case) { runWhitespaceHandler(rule, content, line) }, case)
}

internal fun runWhitespaceHandler(rule: String, content: String, line: Int): org.eclipse.lsp4j.TextEdit? {
    val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
        code = rule,
        message = "msg",
        line = line,
        startChar = 0,
        endChar = 0,
    )
    val handler = assertNotNull(FixHandlerRegistry.getHandler(rule))
    return handler(FixContext(diagnostic, content, content.lines(), "file:///test.groovy"))
}
