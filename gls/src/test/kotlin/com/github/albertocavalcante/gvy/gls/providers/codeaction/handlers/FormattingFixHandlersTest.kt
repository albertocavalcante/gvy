// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codeaction.handlers

import com.github.albertocavalcante.gvy.gls.providers.codeaction.FixContext
import com.github.albertocavalcante.gvy.gls.providers.codeaction.FixHandlerRegistry
import com.github.albertocavalcante.gvy.gls.providers.codeaction.TestDiagnosticFactory
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import kotlin.test.assertNotNull

/**
 * Tests for formatting-related fix handlers.
 * Covers SpaceBeforeOpeningBrace.
 */
class FormattingFixHandlersTest {

    // ========================================================================
    // Unit Tests for SpaceBeforeOpeningBrace
    // ========================================================================

    @Test
    fun `space before brace handler adds space in method declaration`() {
        val content = "def foo(){}"
        val lines = content.lines()
        val braceIndex = 9 // Position of '{'
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "SpaceBeforeOpeningBrace",
            message = "The opening brace is not preceded by a space",
            line = 0,
            startChar = braceIndex,
            endChar = braceIndex + 1,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("SpaceBeforeOpeningBrace"),
            "SpaceBeforeOpeningBrace handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        // Should insert a space before the brace
        assertEquals(" ", textEdit.newText, "newText should be a single space")
        assertEquals(
            Range(Position(0, braceIndex), Position(0, braceIndex)),
            textEdit.range,
            "Range should be zero-width at the brace position",
        )
    }

    @Test
    fun `space before brace handler adds space in closure`() {
        val content = "list.each{}"
        val lines = content.lines()
        val braceIndex = 9 // Position of '{'
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "SpaceBeforeOpeningBrace",
            message = "The opening brace is not preceded by a space",
            line = 0,
            startChar = braceIndex,
            endChar = braceIndex + 1,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("SpaceBeforeOpeningBrace"),
            "SpaceBeforeOpeningBrace handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        assertEquals(" ", textEdit.newText, "newText should be a single space")
        assertEquals(
            Range(Position(0, braceIndex), Position(0, braceIndex)),
            textEdit.range,
            "Range should be zero-width at the brace position",
        )
    }

    @Test
    fun `space before brace handler adds space in if statement`() {
        val content = "if(x){}"
        val lines = content.lines()
        val braceIndex = 5 // Position of '{'
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "SpaceBeforeOpeningBrace",
            message = "The opening brace is not preceded by a space",
            line = 0,
            startChar = braceIndex,
            endChar = braceIndex + 1,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("SpaceBeforeOpeningBrace"),
            "SpaceBeforeOpeningBrace handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        assertEquals(" ", textEdit.newText, "newText should be a single space")
        assertEquals(
            Range(Position(0, braceIndex), Position(0, braceIndex)),
            textEdit.range,
            "Range should be zero-width at the brace position",
        )
    }

    @Test
    fun `space before brace handler adds space in class declaration`() {
        val content = "class Foo{}"
        val lines = content.lines()
        val braceIndex = 9 // Position of '{'
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "SpaceBeforeOpeningBrace",
            message = "The opening brace is not preceded by a space",
            line = 0,
            startChar = braceIndex,
            endChar = braceIndex + 1,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("SpaceBeforeOpeningBrace"),
            "SpaceBeforeOpeningBrace handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        assertEquals(" ", textEdit.newText, "newText should be a single space")
        assertEquals(
            Range(Position(0, braceIndex), Position(0, braceIndex)),
            textEdit.range,
            "Range should be zero-width at the brace position",
        )
    }

    @Test
    fun `space before brace handler returns null when space already exists`() {
        val content = "def foo() {}"
        val lines = content.lines()
        val braceIndex = 10 // Position of '{'
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "SpaceBeforeOpeningBrace",
            message = "The opening brace is not preceded by a space",
            line = 0,
            startChar = braceIndex,
            endChar = braceIndex + 1,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("SpaceBeforeOpeningBrace"),
            "SpaceBeforeOpeningBrace handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler(context)

        assertNull(textEdit, "Handler should return null when space already exists")
    }

    @Test
    fun `space before brace handler returns null when tab exists before brace`() {
        val content = "def foo()\t{}"
        val lines = content.lines()
        val braceIndex = content.indexOf('{')
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "SpaceBeforeOpeningBrace",
            message = "Missing space before brace",
            line = 0,
            startChar = braceIndex,
            endChar = braceIndex + 1,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("SpaceBeforeOpeningBrace"),
            "SpaceBeforeOpeningBrace handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler(context)

        assertNull(textEdit, "Handler should return null when tab exists before brace")
    }

    @Test
    fun `space before brace handler returns null for out of bounds line`() {
        val content = "def foo(){}"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "SpaceBeforeOpeningBrace",
            message = "The opening brace is not preceded by a space",
            line = 99, // Out of bounds
            startChar = 8,
            endChar = 9,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("SpaceBeforeOpeningBrace"),
            "SpaceBeforeOpeningBrace handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler(context)

        assertNull(textEdit, "Handler should return null for out of bounds line")
    }

    @Test
    fun `space before brace handler handles multiline content`() {
        val content = "line1\ndef foo(){}\nline3"
        val lines = content.lines()
        val braceIndex = 9 // Position of '{' on line 1
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "SpaceBeforeOpeningBrace",
            message = "The opening brace is not preceded by a space",
            line = 1, // Second line has the brace
            startChar = braceIndex,
            endChar = braceIndex + 1,
        )

        val handler = assertNotNull(
            FixHandlerRegistry.getHandler("SpaceBeforeOpeningBrace"),
            "SpaceBeforeOpeningBrace handler should be registered",
        )

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = assertNotNull(handler(context), "Handler should return a TextEdit")

        assertEquals(" ", textEdit.newText, "newText should be a single space")
        assertEquals(1, textEdit.range.start.line, "Range should be on line 1")
        assertEquals(braceIndex, textEdit.range.start.character, "Range should start at brace position")
        assertEquals(braceIndex, textEdit.range.end.character, "Range should end at brace position")
    }

    // ========================================================================
    // Token-aware Unit Tests for UnnecessarySemicolon & BlankLineBeforePackage
    // ========================================================================

    @Test
    fun `semicolon handler removes code semicolon before trailing line comment`() {
        val content = "def x = 1; // comment"
        val semicolonIndex = content.indexOf(';')
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessarySemicolon",
            message = "Unnecessary semicolon",
            line = 0,
            startChar = semicolonIndex,
            endChar = semicolonIndex + 1,
        )

        val handler = assertNotNull(FixHandlerRegistry.getHandler("UnnecessarySemicolon"))
        val textEdit = assertNotNull(handler(FixContext(diagnostic, content, content.lines(), "file:///test.groovy")))

        assertEquals("", textEdit.newText)
        assertEquals(Range(Position(0, semicolonIndex), Position(0, semicolonIndex + 1)), textEdit.range)
    }

    @Test
    fun `semicolon handler returns null when semicolon is inside line comment`() {
        val content = "def x = 1 // note;"
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessarySemicolon",
            message = "Unnecessary semicolon",
            line = 0,
            startChar = 0,
            endChar = content.length,
        )

        val handler = assertNotNull(FixHandlerRegistry.getHandler("UnnecessarySemicolon"))
        val textEdit = handler(FixContext(diagnostic, content, content.lines(), "file:///test.groovy"))

        assertNull(textEdit, "Handler must not delete semicolon inside comment")
    }

    @Test
    fun `semicolon handler returns null when semicolon separates statements on same line`() {
        val content = "def a = 1; def b = 2"
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessarySemicolon",
            message = "Unnecessary semicolon",
            line = 0,
            startChar = 0,
            endChar = content.length,
        )

        val handler = assertNotNull(FixHandlerRegistry.getHandler("UnnecessarySemicolon"))
        val textEdit = handler(FixContext(diagnostic, content, content.lines(), "file:///test.groovy"))

        assertNull(textEdit, "Handler must not delete statement-separating semicolon")
    }

    @Test
    fun `blank line before package finds package after inline block comment`() {
        val content = "\n/* header */ package com.example"
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "BlankLineBeforePackage",
            message = "File has blank line(s) before the package statement",
            line = 1,
            startChar = 0,
            endChar = 32,
        )

        val handler = assertNotNull(FixHandlerRegistry.getHandler("BlankLineBeforePackage"))
        val textEdit = assertNotNull(handler(FixContext(diagnostic, content, content.lines(), "file:///test.groovy")))

        assertEquals("", textEdit.newText)
        assertEquals(Range(Position(0, 0), Position(1, 0)), textEdit.range)
    }

    @Test
    fun `blank line before package finds package followed directly by block comment`() {
        val content = "\npackage/*comment*/com.example"
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "BlankLineBeforePackage",
            message = "File has blank line(s) before the package statement",
            line = 1,
            startChar = 0,
            endChar = 29,
        )

        val handler = assertNotNull(FixHandlerRegistry.getHandler("BlankLineBeforePackage"))
        val textEdit = assertNotNull(handler(FixContext(diagnostic, content, content.lines(), "file:///test.groovy")))

        assertEquals("", textEdit.newText)
        assertEquals(Range(Position(0, 0), Position(1, 0)), textEdit.range)
    }
}
