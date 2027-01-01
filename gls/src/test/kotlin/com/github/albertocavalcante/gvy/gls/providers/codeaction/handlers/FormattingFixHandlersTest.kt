// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codeaction.handlers

import com.github.albertocavalcante.gvy.diagnostics.api.DiagnosticConfiguration
import com.github.albertocavalcante.gvy.diagnostics.api.WorkspaceContext
import com.github.albertocavalcante.gvy.diagnostics.codenarc.CodeNarcDiagnosticProvider
import com.github.albertocavalcante.gvy.diagnostics.codenarc.RulesetConfiguration
import com.github.albertocavalcante.gvy.diagnostics.codenarc.RulesetResolver
import com.github.albertocavalcante.gvy.gls.providers.codeaction.FixContext
import com.github.albertocavalcante.gvy.gls.providers.codeaction.FixHandlerRegistry
import com.github.albertocavalcante.gvy.gls.providers.codeaction.LintFixAction
import com.github.albertocavalcante.gvy.gls.providers.codeaction.TestDiagnosticFactory
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.nio.file.Path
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

    @Test
    fun `space before brace handler refuses GString interpolation braces and non-code braces`() {
        val handler = assertNotNull(FixHandlerRegistry.getHandler("SpaceBeforeOpeningBrace"))
        val gstring = "stage(\"deploy \${env}\"){ println 1 }"
        val interpBraceIndex = gstring.indexOf('{')
        val interpDiag = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "SpaceBeforeOpeningBrace",
            message = "The opening brace is not preceded by a space",
            line = 0,
            startChar = interpBraceIndex,
            endChar = interpBraceIndex + 1,
        )
        assertNull(
            handler(FixContext(interpDiag, gstring, gstring.lines(), "file:///test.groovy")),
            "Handler must never insert a space inside \${...} GString interpolation",
        )

        val stringBrace = "def s = \"{\""
        val stringBraceIndex = stringBrace.indexOf('{')
        val stringBraceDiag = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "SpaceBeforeOpeningBrace",
            message = "The opening brace is not preceded by a space",
            line = 0,
            startChar = stringBraceIndex,
            endChar = stringBraceIndex + 1,
        )
        assertNull(
            handler(FixContext(stringBraceDiag, stringBrace, stringBrace.lines(), "file:///test.groovy")),
            "Handler must never edit a brace inside a string literal",
        )

        val leadingBrace = "{ println 1 }"
        val leadingDiag = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "SpaceBeforeOpeningBrace",
            message = "The opening brace is not preceded by a space",
            line = 0,
            startChar = 0,
            endChar = 1,
        )
        assertNull(
            handler(FixContext(leadingDiag, leadingBrace, leadingBrace.lines(), "file:///test.groovy")),
            "Handler must not insert space before column-0 brace",
        )
    }

    @Test
    fun `space before brace end-to-end fixes real brace after GString interpolation or spaced brace`() {
        val cases = listOf(
            "stage(\"deploy \${env}\"){ println 1 }" to "stage(\"deploy \${env}\") { println 1 }",
            "xs.each { x -> if (x > 0){ println x } }" to "xs.each { x -> if (x > 0) { println x } }",
        )
        val provider = formattingRulesProvider()
        val uri = "file:///test.groovy"
        for ((content, expected) in cases) {
            val diagnostic = provider.analyzeAndGetDiagnostics(content, "Test.groovy")
                .single { it.code.left == "SpaceBeforeOpeningBrace" }
            val action = LintFixAction().createLintFixActions(uri, listOf(diagnostic), content).single()
            val edit = action.edit.changes.getValue(uri).single()
            val index = TextIndex(content)
            val actual = content.replaceRange(
                index.offsetOf(edit.range.start),
                index.offsetOf(edit.range.end),
                edit.newText,
            )
            assertEquals(expected, actual, "SpaceBeforeOpeningBrace on: $content")
        }
    }

    @Test
    fun `semicolon handler refuses empty-body semicolons for while, for, if, and else`() {
        val handler = assertNotNull(FixHandlerRegistry.getHandler("UnnecessarySemicolon"))
        val unsafeCases = listOf(
            "while (i++ < 3);\nprintln i" to 0,
            "for (int i = 0; i < 3; i++);\nprintln 'done'" to 0,
            "if (n > 100);\nprintln n" to 0,
            "if (n > 100)\n    ;\nprintln n" to 1,
            "if (ok) { a() } else;\nprintln 'after'" to 0,
            "if (ok) { a() } else\n    ;\nprintln 'after'" to 1,
        )
        for ((content, line) in unsafeCases) {
            val lines = content.lines()
            val semiCol = lines[line].lastIndexOf(';')
            val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
                code = "UnnecessarySemicolon",
                message = "Semicolon is unnecessary",
                line = line,
                startChar = semiCol,
                endChar = semiCol + 1,
            )
            assertNull(
                handler(FixContext(diagnostic, content, lines, "file:///test.groovy")),
                "Handler must not remove control-flow empty-body semicolon: $content",
            )
        }

        val safeCases = listOf("foo();", "if (ok) foo();")
        for (content in safeCases) {
            val semiCol = content.lastIndexOf(';')
            val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
                code = "UnnecessarySemicolon",
                message = "Semicolon is unnecessary",
                line = 0,
                startChar = semiCol,
                endChar = semiCol + 1,
            )
            val edit = assertNotNull(
                handler(FixContext(diagnostic, content, content.lines(), "file:///test.groovy")),
                "Handler should still remove trailing semicolon for: $content",
            )
            assertEquals("", edit.newText)
            assertEquals(Range(Position(0, semiCol), Position(0, semiCol + 1)), edit.range)
        }
    }

    private fun formattingRulesProvider(): CodeNarcDiagnosticProvider {
        val workspace = object : WorkspaceContext {
            override val root: Path? = null
            override fun getConfiguration() = object : DiagnosticConfiguration {
                override val isEnabled = true
                override val propertiesFile: String? = null
                override val autoDetectConfig = false
            }
        }
        val resolver = object : RulesetResolver {
            override fun resolve(context: WorkspaceContext) = RulesetConfiguration(
                rulesetContent = "ruleset { ruleset('rulesets/formatting.xml') }",
            )
        }
        return CodeNarcDiagnosticProvider(workspace, rulesetResolver = resolver)
    }
}
