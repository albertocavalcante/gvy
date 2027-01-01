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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for convention-related fix handlers covering class and string literals:
 * UnnecessaryDotClass and UnnecessaryGString.
 */
class ConventionLiteralsFixHandlersTest {
    // ========================================================================
    // Unit Tests for UnnecessaryDotClass
    // ========================================================================

    @Test
    fun `dotClass quick fix uses the range produced by real CodeNarc diagnostics`() {
        val cases = listOf(
            "def c = String.class" to "def c = String",
            "    def c = java.util.Map.Entry.class" to "    def c = java.util.Map.Entry",
            "foo.classLoader; def c = String.class" to "foo.classLoader; def c = String",
            "println 'String.class'; def c = String.class" to "println 'String.class'; def c = String",
            "def s = '''\r\n😀String.class'''; def c = String.class" to
                "def s = '''\r\n😀String.class'''; def c = String",
            "def x = obj.@String.class; def c = String.class" to
                "def x = obj.@String.class; def c = String",
        )
        val provider = dotClassProvider()
        val uri = "file:///test.groovy"
        for ((content, expected) in cases) {
            val name = expected.substringAfterLast(" = ")
            val diagnostic = provider.analyzeAndGetDiagnostics(content, "Test.groovy")
                .single {
                    it.code.left == "UnnecessaryDotClass" && it.message == "$name.class can be rewritten as $name"
                }
            val action = LintFixAction().createLintFixActions(uri, listOf(diagnostic), content).single()
            val edit = action.edit.changes.getValue(uri).single()

            val index = TextIndex(content)
            val actual = content.replaceRange(
                index.offsetOf(edit.range.start),
                index.offsetOf(edit.range.end),
                edit.newText,
            )

            assertEquals(expected, actual, content)
        }
    }

    @Test
    fun `dotClass quick fix refuses ambiguous occurrences`() {
        val cases = listOf(
            "def a = String.class; def b = String.class",
            "def s = '''\nString.class'''; def a = String.class; def b = String.class",
        )
        for (content in cases) {
            val diagnostics = dotClassProvider().analyzeAndGetDiagnostics(content, "Test.groovy")
                .filter { it.code.left == "UnnecessaryDotClass" }

            assertEquals(2, diagnostics.size)
            assertTrue(LintFixAction().createLintFixActions("file:///test.groovy", diagnostics, content).isEmpty())
        }
    }

    @Test
    fun `dotClass quick fix refuses a range inside multiline text`() {
        val content = "def s = '''\r\nString.class\r\n'''"
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryDotClass",
            message = "String.class can be rewritten as String",
            line = 1,
            startChar = 0,
            endChar = 12,
        )
        val handler = requireNotNull(FixHandlerRegistry.getHandler("UnnecessaryDotClass"))

        assertNull(handler(FixContext(diagnostic, content, content.lines(), "file:///test.groovy")))
    }

    @Test
    fun `dotClass quick fix refuses a stale range or changed class name`() {
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryDotClass",
            message = "String.class can be rewritten as String",
            line = 0,
            startChar = 0,
            endChar = 12,
        )
        val contents = listOf("String.classLoader", "Object.class", "String.class; String.class")
        for (content in contents) {
            assertTrue(
                LintFixAction().createLintFixActions("file:///test.groovy", listOf(diagnostic), content).isEmpty(),
            )
        }
    }

    private fun dotClassProvider(): CodeNarcDiagnosticProvider {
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
                rulesetContent = "ruleset { ruleset('rulesets/unnecessary.xml') }",
            )
        }
        return CodeNarcDiagnosticProvider(workspace, rulesetResolver = resolver)
    }

    @Test
    fun `dotClass handler removes dot class from String class`() {
        val content = "String.class"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryDotClass",
            message = "String.class can be rewritten as String",
            line = 0,
            startChar = 0,
            endChar = 12, // "String.class".length
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryDotClass")
        assertNotNull(handler, "UnnecessaryDotClass handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("String", textEdit!!.newText, "Should remove .class suffix")
        assertEquals(0, textEdit.range.start.line)
        assertEquals(0, textEdit.range.start.character)
        assertEquals(0, textEdit.range.end.line)
        assertEquals(12, textEdit.range.end.character)
    }

    @Test
    fun `dotClass handler removes dot class from Integer class`() {
        val content = "Integer.class"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryDotClass",
            message = "Integer.class can be rewritten as Integer",
            line = 0,
            startChar = 0,
            endChar = 13, // "Integer.class".length
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryDotClass")
        assertNotNull(handler, "UnnecessaryDotClass handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("Integer", textEdit!!.newText, "Should remove .class suffix")
    }

    @Test
    fun `dotClass handler handles fully qualified class names`() {
        val content = "java.lang.String.class"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryDotClass",
            message = "java.lang.String.class can be rewritten as java.lang.String",
            line = 0,
            startChar = 0,
            endChar = 22, // "java.lang.String.class".length
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryDotClass")
        assertNotNull(handler, "UnnecessaryDotClass handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("java.lang.String", textEdit!!.newText, "Should remove .class suffix from fully qualified name")
    }

    @Test
    fun `dotClass handler handles indented class literals`() {
        val content = "    def type = String.class"
        val lines = content.lines()
        val classLiteralStart = content.indexOf("String.class")
        val classLiteralEnd = classLiteralStart + "String.class".length
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryDotClass",
            message = "String.class can be rewritten as String",
            line = 0,
            startChar = classLiteralStart,
            endChar = classLiteralEnd,
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryDotClass")
        assertNotNull(handler, "UnnecessaryDotClass handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("String", textEdit!!.newText, "Should remove .class suffix")
        assertEquals(0, textEdit.range.start.line)
        assertEquals(classLiteralStart, textEdit.range.start.character)
        assertEquals(0, textEdit.range.end.line)
        assertEquals(classLiteralEnd, textEdit.range.end.character)
    }

    @Test
    fun `dotClass handler handles inner class references`() {
        val content = "Map.Entry.class"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryDotClass",
            message = "Map.Entry.class can be rewritten as Map.Entry",
            line = 0,
            startChar = 0,
            endChar = 15, // "Map.Entry.class".length
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryDotClass")
        assertNotNull(handler, "UnnecessaryDotClass handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("Map.Entry", textEdit!!.newText, "Should remove .class suffix from inner class")
    }

    // ========================================================================
    // Property Tests for UnnecessaryGString
    // ========================================================================

    /**
     * Property test: GString to Single-Quoted String
     * **Feature: codenarc-lint-fixes**
     *
     * For any GString (double-quoted string) without interpolation and without
     * embedded single quotes, applying the UnnecessaryGString fix should convert
     * it to a single-quoted string.
     */
    @Test
    fun `property - gstring to single quote conversion produces correct result`() {
        var checked = 0
        for (string in gstringsWithoutSingleQuotes()) {
            assertConventionEdit(
                "UnnecessaryGString",
                string.code,
                string.startIndex,
                string.endIndex,
                string.expectedOutput,
            )
            checked++
        }
        assertEquals(10, checked)
    }

    /**
     * Data class to hold GString test information.
     */
    data class GStringInfo(
        val code: String,
        val startIndex: Int,
        val endIndex: Int,
        val expectedOutput: String,
    )

    private fun gstringsWithoutSingleQuotes(): List<GStringInfo> = listOf(
        // Basic string conversions
        GStringInfo("def s = \"hello\"", 8, 15, "'hello'"),
        GStringInfo("def s = \"world\"", 8, 15, "'world'"),
        GStringInfo("def s = \"test\"", 8, 14, "'test'"),
        GStringInfo("def s = \"value\"", 8, 15, "'value'"),
        // Strings with numbers
        GStringInfo("def s = \"test123\"", 8, 17, "'test123'"),
        GStringInfo("def s = \"123\"", 8, 13, "'123'"),
        // Strings with special characters (but no single quotes)
        GStringInfo("def s = \"hello-world\"", 8, 21, "'hello-world'"),
        GStringInfo("def s = \"foo_bar\"", 8, 17, "'foo_bar'"),
        GStringInfo("def s = \"camelCase\"", 8, 19, "'camelCase'"),
        // Empty string
        GStringInfo("def s = \"\"", 8, 10, "''"),
    )

    // ========================================================================
    // Unit Tests for UnnecessaryGString
    // ========================================================================

    @Test
    fun `gstring handler converts double quotes to single quotes`() {
        // Positions verified by Python: "hello" at 8-15
        val content = "def s = \"hello\""
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryGString",
            message = "The String 'hello' can be wrapped in single quotes",
            line = 0,
            startChar = 8, // Start of "hello"
            endChar = 15, // End of "hello"
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryGString")
        assertNotNull(handler, "UnnecessaryGString handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("'hello'", textEdit!!.newText, "Should convert to single-quoted string")
        assertEquals(0, textEdit.range.start.line)
        assertEquals(8, textEdit.range.start.character)
        assertEquals(0, textEdit.range.end.line)
        assertEquals(15, textEdit.range.end.character)
    }

    @Test
    fun `gstring handler converts empty string`() {
        // Positions verified by Python: "" at 8-10
        val content = "def s = \"\""
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryGString",
            message = "The String '' can be wrapped in single quotes",
            line = 0,
            startChar = 8, // Start of ""
            endChar = 10, // End of ""
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryGString")
        assertNotNull(handler, "UnnecessaryGString handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("''", textEdit!!.newText, "Should convert empty string to single quotes")
        assertEquals(8, textEdit.range.start.character)
        assertEquals(10, textEdit.range.end.character)
    }

    @Test
    fun `gstring handler handles indented string`() {
        // Positions verified by Python: "world" at 12-19
        val content = "    def s = \"world\""
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryGString",
            message = "The String 'world' can be wrapped in single quotes",
            line = 0,
            startChar = 12, // Start of "world"
            endChar = 19, // End of "world"
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryGString")
        assertNotNull(handler, "UnnecessaryGString handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("'world'", textEdit!!.newText, "Should convert to single-quoted string")
        assertEquals(12, textEdit.range.start.character)
        assertEquals(19, textEdit.range.end.character)
    }

    @Test
    fun `gstring handler returns null for string containing single quote`() {
        // Strings containing single quotes should NOT be converted
        // Positions verified by Python: "it's" at 8-14
        val content = "def s = \"it's\""
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryGString",
            message = "The String 'it's' can be wrapped in single quotes",
            line = 0,
            startChar = 8,
            endChar = 14,
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryGString")
        assertNotNull(handler, "UnnecessaryGString handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        // Handler should return null because converting to single quotes would break syntax
        assertEquals(null, textEdit, "Should return null for strings containing single quotes")
    }

    @Test
    fun `gstring handler preserves escape sequences`() {
        // Positions verified by Python: "hello\nworld" at 8-22
        val content = "def s = \"hello\\nworld\""
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryGString",
            message = "The String 'hello\\nworld' can be wrapped in single quotes",
            line = 0,
            startChar = 8,
            endChar = 22,
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryGString")
        assertNotNull(handler, "UnnecessaryGString handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("'hello\\nworld'", textEdit!!.newText, "Should preserve escape sequences")
    }

    @Test
    fun `gstring handler handles long variable names like in screenshot`() {
        // This reproduces the exact case from the user's screenshot
        // Positions verified by Python: "myCustomDynamicPropertyValue" at 15-45
        val content = "        return \"myCustomDynamicPropertyValue\""
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryGString",
            message = "The String 'myCustomDynamicPropertyValue' can be wrapped in single quotes",
            line = 0,
            startChar = 15,
            endChar = 45,
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryGString")
        assertNotNull(handler, "UnnecessaryGString handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("'myCustomDynamicPropertyValue'", textEdit!!.newText, "Should convert to single-quoted string")
        assertEquals(15, textEdit.range.start.character)
        assertEquals(45, textEdit.range.end.character)
    }

    @Test
    fun `gstring handler returns null when text is not a double-quoted string`() {
        // Edge case: diagnostic range points to something that's not a double-quoted string
        val content = "def s = 'already single quoted'"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryGString",
            message = "The String 'already single quoted' can be wrapped in single quotes",
            line = 0,
            startChar = 8,
            endChar = 31,
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryGString")
        assertNotNull(handler, "UnnecessaryGString handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        // Handler should return null because the text doesn't start with double quote
        assertEquals(null, textEdit, "Should return null when text is not double-quoted")
    }

    @Test
    fun `gstring handler handles multiline content`() {
        // Test with content spanning multiple lines, but the string is on one line
        val content = "class Test {\n    def s = \"value\"\n}"
        val lines = content.lines()
        // The string is on line 1 (0-indexed), "value" is at position 12-19 on that line
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryGString",
            message = "The String 'value' can be wrapped in single quotes",
            line = 1,
            startChar = 12,
            endChar = 19,
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryGString")
        assertNotNull(handler, "UnnecessaryGString handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("'value'", textEdit!!.newText, "Should convert to single-quoted string")
        assertEquals(1, textEdit.range.start.line)
        assertEquals(12, textEdit.range.start.character)
        assertEquals(1, textEdit.range.end.line)
        assertEquals(19, textEdit.range.end.character)
    }

    @Test
    fun `gstring handler handles string with only whitespace`() {
        // Whitespace-only string
        val content = "def s = \"   \""
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryGString",
            message = "The String '   ' can be wrapped in single quotes",
            line = 0,
            startChar = 8,
            endChar = 13,
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryGString")
        assertNotNull(handler, "UnnecessaryGString handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("'   '", textEdit!!.newText, "Should convert whitespace-only string")
    }

    @Test
    fun `gstring handler returns null for string containing escaped double quotes`() {
        // Strings with escaped double quotes should NOT be converted
        // because in single-quoted strings, \" is literal backslash + quote
        // Content: "hello \"world\"" -> raw value: hello "world"
        // If converted to 'hello \"world\"' -> raw value: hello \"world\" (incorrect!)
        val content = "def s = \"hello \\\"world\\\"\""
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryGString",
            message = "The String 'hello \"world\"' can be wrapped in single quotes",
            line = 0,
            startChar = 8,
            endChar = 25,
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryGString")
        assertNotNull(handler, "UnnecessaryGString handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        // Handler should return null because converting would change string semantics
        assertEquals(null, textEdit, "Should return null for strings containing escaped double quotes")
    }
}
