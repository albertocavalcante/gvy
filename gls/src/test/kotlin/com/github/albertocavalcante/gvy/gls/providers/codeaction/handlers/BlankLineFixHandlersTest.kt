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
import kotlin.test.assertNotNull

/**
 * Tests for blank-line fix handlers (ConsecutiveBlankLines, BlankLineBeforePackage) and line-convention robustness.
 */
class BlankLineFixHandlersTest {

    // ========================================================================
    // Property Tests for ConsecutiveBlankLines
    // ========================================================================

    /**
     * Property test: Consecutive Blank Lines Reduction
     * **Feature: codenarc-lint-fixes, Property 5: Consecutive Blank Lines Reduction**
     * **Validates: Requirements 2.3**
     *
     * For any sequence of N consecutive blank lines where N >= 2, applying the ConsecutiveBlankLines fix
     * should result in exactly 1 blank line.
     */
    @Test
    fun `property - consecutive blank lines reduction produces single blank line`() {
        var checked = 0
        for (before in listOf("def x = 1", "class Foo {", "println 'hello'", "int value = 42")) {
            for (after in listOf("def y = 2", "}", "println 'world'", "return result")) {
                for (count in 2..5) {
                    // The blank lines start at line 1; the first one stays.
                    val content = "$before\n${"\n".repeat(count)}$after"
                    val expected = TextEdit(Range(Position(2, 0), Position(1 + count, 0)), "")
                    val case = "$count blank lines between '$before' and '$after'"
                    assertEquals(expected, whitespaceEditFor("ConsecutiveBlankLines", content, line = 1), case)
                    checked++
                }
            }
        }
        assertEquals(64, checked)
    }

    // ========================================================================
    // Unit Tests for ConsecutiveBlankLines
    // ========================================================================

    @Test
    fun `consecutive blank lines handler reduces 3 blank lines to 1`() {
        val content = "def x = 1\n\n\n\ndef y = 2"
        val lines = content.lines()
        // Lines: ["def x = 1", "", "", "", "def y = 2"]
        // Blank lines are at indices 1, 2, 3 (3 blank lines)
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "ConsecutiveBlankLines",
            message = "File has 3 consecutive blank lines",
            line = 1, // First blank line
            startChar = 0,
            endChar = 0,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("ConsecutiveBlankLines"),
            "ConsecutiveBlankLines handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        // Should remove 2 blank lines (keep 1), so range should cover lines 2-3 (inclusive of newline)
        assertEquals("", textEdit.newText, "newText should be empty for deletion")
        assertEquals(2, textEdit.range.start.line, "Range should start at second blank line")
        assertEquals(0, textEdit.range.start.character, "Range should start at beginning of line")
        assertEquals(4, textEdit.range.end.line, "Range should end at line after last blank line")
        assertEquals(0, textEdit.range.end.character, "Range should end at beginning of next line")
    }

    @Test
    fun `consecutive blank lines handler reduces 2 blank lines to 1`() {
        val content = "def x = 1\n\n\ndef y = 2"
        val lines = content.lines()
        // Lines: ["def x = 1", "", "", "def y = 2"]
        // Blank lines are at indices 1, 2 (2 blank lines)
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "ConsecutiveBlankLines",
            message = "File has 2 consecutive blank lines",
            line = 1, // First blank line
            startChar = 0,
            endChar = 0,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("ConsecutiveBlankLines"),
            "ConsecutiveBlankLines handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        // Should remove 1 blank line (keep 1), so range should cover line 2
        assertEquals("", textEdit.newText, "newText should be empty for deletion")
        assertEquals(2, textEdit.range.start.line, "Range should start at second blank line")
        assertEquals(0, textEdit.range.start.character, "Range should start at beginning of line")
        assertEquals(3, textEdit.range.end.line, "Range should end at line after last blank line")
        assertEquals(0, textEdit.range.end.character, "Range should end at beginning of next line")
    }

    @Test
    fun `consecutive blank lines handler returns null for out of bounds line`() {
        val content = "def x = 1"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "ConsecutiveBlankLines",
            message = "File has 2 consecutive blank lines",
            line = 10, // Out of bounds
            startChar = 0,
            endChar = 0,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("ConsecutiveBlankLines"),
            "ConsecutiveBlankLines handler should be registered",
        )
        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler(context)

        assertNull(textEdit, "Handler should return null for out of bounds line")
    }

    @Test
    fun `consecutive blank lines handler handles blank lines at end of file`() {
        val content = "def x = 1\n\n\n"
        val lines = content.lines()
        // Lines: ["def x = 1", "", "", ""]
        // Blank lines are at indices 1, 2, 3 (3 blank lines total)
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "ConsecutiveBlankLines",
            message = "File has 3 consecutive blank lines",
            line = 1, // First blank line
            startChar = 0,
            endChar = 0,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("ConsecutiveBlankLines"),
            "ConsecutiveBlankLines handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        // Should remove 2 blank lines (keep 1), range covers lines 2-3
        assertEquals("", textEdit.newText, "newText should be empty for deletion")
        assertEquals(2, textEdit.range.start.line, "Range should start at second blank line")
        assertEquals(4, textEdit.range.end.line, "Range should end at line after last blank line")
    }

    @Test
    fun `consecutive blank lines handler handles blank lines at start of file`() {
        val content = "\n\n\ndef x = 1"
        val lines = content.lines()
        // Lines: ["", "", "", "def x = 1"]
        // Blank lines are at indices 0, 1, 2 (3 blank lines)
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "ConsecutiveBlankLines",
            message = "File has 3 consecutive blank lines",
            line = 0, // First blank line
            startChar = 0,
            endChar = 0,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("ConsecutiveBlankLines"),
            "ConsecutiveBlankLines handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        // Should remove 2 blank lines (keep 1)
        assertEquals("", textEdit.newText, "newText should be empty for deletion")
        assertEquals(1, textEdit.range.start.line, "Range should start at second blank line")
        assertEquals(3, textEdit.range.end.line, "Range should end at line after last blank line")
    }

    // ========================================================================
    // Unit Tests for BlankLineBeforePackage
    // ========================================================================

    @Test
    fun `blank line before package handler removes single blank line before package`() {
        val content = "\npackage com.example"
        val lines = content.lines()
        // Lines: ["", "package com.example"]
        // Blank line at index 0, package at index 1
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "BlankLineBeforePackage",
            message = "File has blank line(s) before the package statement",
            line = 1, // Package statement line
            startChar = 0,
            endChar = 19,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("BlankLineBeforePackage"),
            "BlankLineBeforePackage handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        // Should remove the blank line before package
        assertEquals("", textEdit.newText, "newText should be empty for deletion")
        assertEquals(0, textEdit.range.start.line, "Range should start at first blank line")
        assertEquals(0, textEdit.range.start.character, "Range should start at beginning of line")
        assertEquals(1, textEdit.range.end.line, "Range should end at package line")
        assertEquals(0, textEdit.range.end.character, "Range should end at beginning of package line")
    }

    @Test
    fun `blank line before package handler removes multiple blank lines before package`() {
        val content = "\n\n\npackage com.example"
        val lines = content.lines()
        // Lines: ["", "", "", "package com.example"]
        // Blank lines at indices 0, 1, 2, package at index 3
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "BlankLineBeforePackage",
            message = "File has blank line(s) before the package statement",
            line = 3, // Package statement line
            startChar = 0,
            endChar = 19,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("BlankLineBeforePackage"),
            "BlankLineBeforePackage handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        // Should remove all blank lines before package
        assertEquals("", textEdit.newText, "newText should be empty for deletion")
        assertEquals(0, textEdit.range.start.line, "Range should start at first blank line")
        assertEquals(0, textEdit.range.start.character, "Range should start at beginning of line")
        assertEquals(3, textEdit.range.end.line, "Range should end at package line")
        assertEquals(0, textEdit.range.end.character, "Range should end at beginning of package line")
    }

    @Test
    fun `blank line before package handler handles whitespace-only lines before package`() {
        val content = "   \n\t\npackage com.example"
        val lines = content.lines()
        // Lines: ["   ", "\t", "package com.example"]
        // Whitespace-only lines at indices 0, 1, package at index 2
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "BlankLineBeforePackage",
            message = "File has blank line(s) before the package statement",
            line = 2, // Package statement line
            startChar = 0,
            endChar = 19,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("BlankLineBeforePackage"),
            "BlankLineBeforePackage handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        // Should remove all whitespace-only lines before package
        assertEquals("", textEdit.newText, "newText should be empty for deletion")
        assertEquals(0, textEdit.range.start.line, "Range should start at first blank line")
        assertEquals(0, textEdit.range.start.character, "Range should start at beginning of line")
        assertEquals(2, textEdit.range.end.line, "Range should end at package line")
        assertEquals(0, textEdit.range.end.character, "Range should end at beginning of package line")
    }

    @Test
    fun `blank line before package handler returns null when package is at line 0`() {
        val content = "package com.example"
        val lines = content.lines()
        // Lines: ["package com.example"]
        // Package at index 0, no blank lines before
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "BlankLineBeforePackage",
            message = "File has blank line(s) before the package statement",
            line = 0, // Package statement line
            startChar = 0,
            endChar = 19,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("BlankLineBeforePackage"),
            "BlankLineBeforePackage handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler(context)

        assertNull(textEdit, "Handler should return null when package is at line 0")
    }

    @Test
    fun `blank line before package handler returns null for out of bounds line`() {
        val content = "package com.example"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "BlankLineBeforePackage",
            message = "File has blank line(s) before the package statement",
            line = 10, // Out of bounds
            startChar = 0,
            endChar = 19,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("BlankLineBeforePackage"),
            "BlankLineBeforePackage handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler(context)

        assertNull(textEdit, "Handler should return null for out of bounds line")
    }

    @Test
    fun `blank line before package handler returns null when no blank lines before package`() {
        val content = "// Comment\npackage com.example"
        val lines = content.lines()
        // Lines: ["// Comment", "package com.example"]
        // Comment at index 0, package at index 1 - no blank lines
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "BlankLineBeforePackage",
            message = "File has blank line(s) before the package statement",
            line = 1, // Package statement line
            startChar = 0,
            endChar = 19,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("BlankLineBeforePackage"),
            "BlankLineBeforePackage handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler(context)

        assertNull(textEdit, "Handler should return null when no blank lines before package")
    }

    // ========================================================================
    // Line-convention robustness
    // ========================================================================

    @Test
    fun `consecutive blank lines fix is identical for every diagnostic in a run of three`() {
        val content = "def x = 1\n\n\n\n\ndef y = 2" // blank lines 1..4
        val edits = (0..4).map { assertNotNull(runWhitespaceHandler("ConsecutiveBlankLines", content, it), "line $it") }

        edits.forEach {
            assertEquals(2, it.range.start.line)
            assertEquals(5, it.range.end.line)
        }
    }

    @Test
    fun `consecutive blank lines fix works when diagnostic is on the line above the run`() {
        val content = "def x = 1\n\n\ndef y = 2"
        val edit = assertNotNull(runWhitespaceHandler("ConsecutiveBlankLines", content, 0))

        assertEquals(2, edit.range.start.line)
        assertEquals(3, edit.range.end.line)
    }

    @Test
    fun `blank line before package fix works with diagnostic on blank line or the line above it`() {
        val content = "// header\n\n\npackage foo"
        for (line in 0..2) {
            val edit = assertNotNull(runWhitespaceHandler("BlankLineBeforePackage", content, line), "line $line")
            assertEquals(1, edit.range.start.line)
            assertEquals(3, edit.range.end.line)
        }
    }

    @Test
    fun `blank line before package skips block comments when locating package`() {
        val content = "/*\n\n license\n*/\n\npackage foo"
        val edit = assertNotNull(runWhitespaceHandler("BlankLineBeforePackage", content, 3))

        assertEquals(4, edit.range.start.line)
        assertEquals(5, edit.range.end.line)
    }

    @Test
    fun `blank line before package returns null when first code line is not package`() {
        assertNull(runWhitespaceHandler("BlankLineBeforePackage", "\n\nimport a.B\npackage foo", 0))
    }

    // ========================================================================
    // UnnecessaryGetter / UnnecessarySetter with ranges as RuleRangeCalculator produces them
    // ========================================================================

    private fun runOnRange(rule: String, line: String, call: String): org.eclipse.lsp4j.TextEdit? {
        val start = line.indexOf(call)
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = rule,
            message = "msg",
            line = 0,
            startChar = start,
            endChar = start + call.length,
        )
        val handler = assertNotNull(FixHandlerRegistry.getHandler(rule))
        return handler(FixContext(diagnostic, line, listOf(line), "file:///test.groovy"))
    }

    @Test
    fun `unnecessary getter and setter fixes apply to the full call range`() {
        val getter = assertNotNull(runOnRange("UnnecessaryGetter", "def n = p.getName()", "getName()"))
        assertEquals("name", getter.newText)

        val setter = assertNotNull(runOnRange("UnnecessarySetter", "p.setName(f(1, 2))", "setName(f(1, 2))"))
        assertEquals("name = f(1, 2)", setter.newText)
    }

    @Test
    fun `consecutive blank lines fix for exactly two blanks works on first or second blank line`() {
        val content = "def x = 1\n\n\ndef y = 2" // blank lines 1 and 2
        // 0 = line above (0-based index read as 1-based), 1 = first blank, 2 = second blank (+1 convention)
        for (line in 0..2) {
            val edit = assertNotNull(runWhitespaceHandler("ConsecutiveBlankLines", content, line), "line $line")
            assertEquals(2, edit.range.start.line, "line $line")
            assertEquals(3, edit.range.end.line, "line $line")
        }
    }

    @Test
    fun `consecutive blank lines handler refuses edits inside multi-line string literals`() {
        val cases = listOf(
            "def s = '''a\n\n\n\nb'''",
            "def s = \"\"\"a\n\n\n\nb\"\"\"",
            "def s = \"\"\"\${a}\n\n\n\${b}\"\"\"",
            "def s = /a\n\n\n\nb/",
            "def s = \$/a\n\n\n\nb/\$",
            "def s = '''unclosed\n\n\n",
        )
        for (content in cases) {
            for (line in 0..2) {
                assertNull(
                    runWhitespaceHandler("ConsecutiveBlankLines", content, line),
                    "ConsecutiveBlankLines must not mutate multi-line string literal at line $line: $content",
                )
            }
        }

        val beforeString = "def x = 1\n\n\n'''hello'''"
        val edit = assertNotNull(runWhitespaceHandler("ConsecutiveBlankLines", beforeString, 1))
        assertEquals(Range(Position(2, 0), Position(3, 0)), edit.range)
        assertEquals("", edit.newText)
    }

    @Test
    fun `blank line before package single blank works on blank line, line above and package line`() {
        val content = "// header\n\npackage foo" // blank at 1, package at 2
        for (line in 0..2) {
            val edit = assertNotNull(runWhitespaceHandler("BlankLineBeforePackage", content, line), "line $line")
            assertEquals(1, edit.range.start.line, "line $line")
            assertEquals(2, edit.range.end.line, "line $line")
        }
    }
}
