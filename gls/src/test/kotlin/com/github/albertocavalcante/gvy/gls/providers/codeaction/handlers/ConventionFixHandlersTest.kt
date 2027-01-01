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
import org.eclipse.lsp4j.TextEdit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import java.nio.file.Path
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for convention-related fix handlers covering modifiers and accessors:
 * UnnecessaryPublicModifier, UnnecessaryDef, UnnecessaryGetter, and UnnecessarySetter.
 */
class ConventionFixHandlersTest {
    companion object {
        /** Length of "public " keyword including trailing space */
        private const val PUBLIC_KEYWORD_LENGTH = 7

        /** Length of "def " keyword including trailing space */
        private const val DEF_KEYWORD_LENGTH = 4
    }

    // ========================================================================
    // Property Tests for UnnecessaryPublicModifier
    // ========================================================================

    /**
     * Property test: Public Modifier Removal
     * **Feature: codenarc-lint-fixes, Property 7: Public Modifier Removal**
     * **Validates: Requirements 4.1**
     *
     * For any declaration containing the `public` modifier, applying the UnnecessaryPublicModifier fix
     * should result in a declaration without the `public ` substring.
     */
    @Test
    fun `property - public modifier removal produces correct result`() {
        var checked = 0
        for (declaration in declarationsWithPublicModifier()) {
            val start = declaration.indexOf("public ")
            assertConventionEdit("UnnecessaryPublicModifier", declaration, start, start + PUBLIC_KEYWORD_LENGTH, "")
            checked++
        }
        assertEquals(9, checked)
    }

    private fun declarationsWithPublicModifier(): List<String> {
        // Generate various Groovy declarations with public modifier
        return listOf(
            "public class Foo {}",
            "public void method() {}",
            "public String getName() { return name }",
            "public int getValue() { return value }",
            "public static void main(String[] args) {}",
            "public final class Bar {}",
            "public abstract class Base {}",
            "public interface Service {}",
            "public enum Status { ACTIVE, INACTIVE }",
        )
    }

    // ========================================================================
    // Unit Tests for UnnecessaryPublicModifier
    // ========================================================================

    @Test
    fun `public modifier handler removes public from class declaration`() {
        val content = "public class Foo {}"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryPublicModifier",
            message = "The public keyword is unnecessary for class declarations",
            line = 0,
            startChar = 0,
            endChar = PUBLIC_KEYWORD_LENGTH,
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryPublicModifier")
        assertNotNull(handler, "UnnecessaryPublicModifier handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("", textEdit!!.newText, "Should remove public keyword")
        assertEquals(0, textEdit.range.start.line)
        assertEquals(0, textEdit.range.start.character)
        assertEquals(0, textEdit.range.end.line)
        assertEquals(PUBLIC_KEYWORD_LENGTH, textEdit.range.end.character)
    }

    @Test
    fun `public modifier handler removes public from method declaration`() {
        val content = "public void method() {}"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryPublicModifier",
            message = "The public keyword is unnecessary for method declarations",
            line = 0,
            startChar = 0,
            endChar = PUBLIC_KEYWORD_LENGTH,
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryPublicModifier")
        assertNotNull(handler, "UnnecessaryPublicModifier handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("", textEdit!!.newText, "Should remove public keyword")
        assertEquals(0, textEdit.range.start.line)
        assertEquals(0, textEdit.range.start.character)
        assertEquals(0, textEdit.range.end.line)
        assertEquals(PUBLIC_KEYWORD_LENGTH, textEdit.range.end.character)
    }

    @Test
    fun `public modifier handler handles indented declarations`() {
        val content = "    public void method() {}"
        val lines = content.lines()
        val publicIndex = content.indexOf("public ")
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryPublicModifier",
            message = "The public keyword is unnecessary for method declarations",
            line = 0,
            startChar = publicIndex,
            endChar = publicIndex + PUBLIC_KEYWORD_LENGTH,
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryPublicModifier")
        assertNotNull(handler, "UnnecessaryPublicModifier handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("", textEdit!!.newText, "Should remove public keyword")
        assertEquals(0, textEdit.range.start.line)
        assertEquals(publicIndex, textEdit.range.start.character)
        assertEquals(0, textEdit.range.end.line)
        assertEquals(publicIndex + PUBLIC_KEYWORD_LENGTH, textEdit.range.end.character)
    }

    // Note: Range validation tests (out of bounds, invalid range) are now handled
    // by RangeValidationTest.kt and RangeValidationPropertyTest.kt since validation
    // is centralized in LintFixAction.isValidRange()

    // ========================================================================
    // Property Tests for UnnecessaryDefInVariableDeclaration
    // ========================================================================

    /**
     * Property test: Def Keyword Removal
     * **Feature: codenarc-lint-fixes, Property 8: Def Keyword Removal**
     * **Validates: Requirements 4.2**
     *
     * For any variable declaration containing both a type and `def`, applying the
     * UnnecessaryDefInVariableDeclaration fix should result in a declaration without `def `.
     */
    @Test
    fun `property - def keyword removal produces correct result`() {
        var checked = 0
        for (declaration in declarationsWithUnnecessaryDef()) {
            val start = declaration.indexOf("def ")
            assertConventionEdit(
                "UnnecessaryDefInVariableDeclaration",
                declaration,
                start,
                start + DEF_KEYWORD_LENGTH,
                "",
            )
            checked++
        }
        assertEquals(9, checked)
    }

    private fun declarationsWithUnnecessaryDef(): List<String> {
        // Generate various Groovy declarations with unnecessary def keyword
        return listOf(
            "def String x",
            "def String name = 'test'",
            "def Integer count = 0",
            "def List items = []",
            "def Map config = [:]",
            "def Boolean flag = true",
            "def Object obj = null",
            "def ArrayList list = new ArrayList()",
            "def HashMap map = new HashMap()",
        )
    }

    // ========================================================================
    // Unit Tests for UnnecessaryDefInVariableDeclaration
    // ========================================================================

    @Test
    fun `def handler removes def from typed variable declaration`() {
        val content = "def String x"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryDefInVariableDeclaration",
            message = "The def keyword is unnecessary when a type is specified",
            line = 0,
            startChar = 0,
            endChar = DEF_KEYWORD_LENGTH,
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryDefInVariableDeclaration")
        assertNotNull(handler, "UnnecessaryDefInVariableDeclaration handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("", textEdit!!.newText, "Should remove def keyword")
        assertEquals(0, textEdit.range.start.line)
        assertEquals(0, textEdit.range.start.character)
        assertEquals(0, textEdit.range.end.line)
        assertEquals(DEF_KEYWORD_LENGTH, textEdit.range.end.character)
    }

    @Test
    fun `def handler removes def from typed variable with initialization`() {
        val content = "def String name = 'test'"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryDefInVariableDeclaration",
            message = "The def keyword is unnecessary when a type is specified",
            line = 0,
            startChar = 0,
            endChar = DEF_KEYWORD_LENGTH,
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryDefInVariableDeclaration")
        assertNotNull(handler, "UnnecessaryDefInVariableDeclaration handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("", textEdit!!.newText, "Should remove def keyword")
        assertEquals(0, textEdit.range.start.line)
        assertEquals(0, textEdit.range.start.character)
        assertEquals(0, textEdit.range.end.line)
        assertEquals(DEF_KEYWORD_LENGTH, textEdit.range.end.character)
    }

    @Test
    fun `def handler handles indented declarations`() {
        val content = "    def String x"
        val lines = content.lines()
        val defIndex = content.indexOf("def ")
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryDefInVariableDeclaration",
            message = "The def keyword is unnecessary when a type is specified",
            line = 0,
            startChar = defIndex,
            endChar = defIndex + DEF_KEYWORD_LENGTH,
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryDefInVariableDeclaration")
        assertNotNull(handler, "UnnecessaryDefInVariableDeclaration handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("", textEdit!!.newText, "Should remove def keyword")
        assertEquals(0, textEdit.range.start.line)
        assertEquals(defIndex, textEdit.range.start.character)
        assertEquals(0, textEdit.range.end.line)
        assertEquals(defIndex + DEF_KEYWORD_LENGTH, textEdit.range.end.character)
    }

    // Note: Range validation tests (out of bounds, invalid range) are now handled
    // by RangeValidationTest.kt and RangeValidationPropertyTest.kt since validation
    // is centralized in LintFixAction.isValidRange()

    // ========================================================================
    // Property Tests for UnnecessaryGetter
    // ========================================================================

    /**
     * Property test: Getter to Property Access
     * **Feature: codenarc-lint-fixes, Property 9: Getter to Property Access**
     * **Validates: Requirements 4.3**
     *
     * For any method call of the form `obj.getXxx()` where Xxx starts with uppercase,
     * applying the UnnecessaryGetter fix should result in `obj.xxx` (property access
     * with lowercase first letter), unless the property name starts with an uppercase
     * letter after "get" (like getURL -> URL).
     */
    @Test
    fun `property - getter to property access produces correct result`() {
        var checked = 0
        for (call in getterCalls()) {
            assertConventionEdit(
                "UnnecessaryGetter",
                call.code,
                call.getterStartIndex,
                call.getterEndIndex,
                call.expectedPropertyAccess,
            )
            checked++
        }
        assertEquals(11, checked)
    }

    /**
     * Data class to hold getter call test information.
     */
    data class GetterCallInfo(
        val code: String,
        val getterStartIndex: Int,
        val getterEndIndex: Int,
        val expectedPropertyAccess: String,
    )

    private fun getterCalls(): List<GetterCallInfo> = listOf(
        // Standard getter calls - lowercase first letter of property
        GetterCallInfo("obj.getName()", 4, 13, "name"),
        GetterCallInfo("obj.getValue()", 4, 14, "value"),
        GetterCallInfo("obj.getCount()", 4, 14, "count"),
        GetterCallInfo("obj.getItems()", 4, 14, "items"),
        GetterCallInfo("obj.getEnabled()", 4, 16, "enabled"),
        GetterCallInfo("obj.getDescription()", 4, 20, "description"),
        // Acronym getters - preserve uppercase (URL, ID, etc.)
        GetterCallInfo("obj.getURL()", 4, 12, "URL"),
        GetterCallInfo("obj.getID()", 4, 11, "ID"),
        GetterCallInfo("obj.getURI()", 4, 12, "URI"),
        GetterCallInfo("obj.getXML()", 4, 12, "XML"),
        // Mixed case after acronym
        GetterCallInfo("obj.getURLString()", 4, 18, "URLString"),
    )

    // ========================================================================
    // Unit Tests for UnnecessaryGetter
    // ========================================================================

    @Test
    fun `getter handler converts getName() to name`() {
        val content = "obj.getName()"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryGetter",
            message = "Unnecessary getter call. Use property access instead.",
            line = 0,
            startChar = 4, // Start of "getName()"
            endChar = 13, // End of "getName()"
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryGetter")
        assertNotNull(handler, "UnnecessaryGetter handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("name", textEdit!!.newText, "Should convert to property access")
        assertEquals(0, textEdit.range.start.line)
        assertEquals(4, textEdit.range.start.character)
        assertEquals(0, textEdit.range.end.line)
        assertEquals(13, textEdit.range.end.character)
    }

    @Test
    fun `getter handler preserves case for acronyms like getURL()`() {
        val content = "obj.getURL()"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryGetter",
            message = "Unnecessary getter call. Use property access instead.",
            line = 0,
            startChar = 4, // Start of "getURL()"
            endChar = 12, // End of "getURL()"
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryGetter")
        assertNotNull(handler, "UnnecessaryGetter handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("URL", textEdit!!.newText, "Should preserve uppercase for acronyms")
        assertEquals(0, textEdit.range.start.line)
        assertEquals(4, textEdit.range.start.character)
        assertEquals(0, textEdit.range.end.line)
        assertEquals(12, textEdit.range.end.character)
    }

    @Test
    fun `getter handler handles indented getter calls`() {
        val content = "    def result = obj.getName()"
        val lines = content.lines()
        val getterStart = content.indexOf("getName()")
        val getterEnd = getterStart + "getName()".length
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryGetter",
            message = "Unnecessary getter call. Use property access instead.",
            line = 0,
            startChar = getterStart,
            endChar = getterEnd,
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryGetter")
        assertNotNull(handler, "UnnecessaryGetter handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("name", textEdit!!.newText, "Should convert to property access")
        assertEquals(0, textEdit.range.start.line)
        assertEquals(getterStart, textEdit.range.start.character)
        assertEquals(0, textEdit.range.end.line)
        assertEquals(getterEnd, textEdit.range.end.character)
    }

    @Test
    fun `getter handler handles getID() correctly`() {
        val content = "user.getID()"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryGetter",
            message = "Unnecessary getter call. Use property access instead.",
            line = 0,
            startChar = 5, // Start of "getID()"
            endChar = 12, // End of "getID()"
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessaryGetter")
        assertNotNull(handler, "UnnecessaryGetter handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("ID", textEdit!!.newText, "Should preserve uppercase for ID")
    }

    // ========================================================================
    // Property Tests for UnnecessarySetter
    // ========================================================================

    /**
     * Property test: Setter to Property Assignment
     * **Feature: codenarc-lint-fixes, Property 10: Setter to Property Assignment**
     * **Validates: Requirements 4.4**
     *
     * For any method call of the form `obj.setXxx(value)` where Xxx starts with uppercase,
     * applying the UnnecessarySetter fix should result in `obj.xxx = value`.
     */
    @Test
    fun `property - setter to property assignment produces correct result`() {
        var checked = 0
        for (call in setterCalls()) {
            assertConventionEdit(
                "UnnecessarySetter",
                call.code,
                call.setterStartIndex,
                call.setterEndIndex,
                call.expectedPropertyAssignment,
            )
            checked++
        }
        assertEquals(9, checked)
    }

    /**
     * Data class to hold setter call test information.
     */
    data class SetterCallInfo(
        val code: String,
        val setterStartIndex: Int,
        val setterEndIndex: Int,
        val expectedPropertyAssignment: String,
    )

    private fun setterCalls(): List<SetterCallInfo> = listOf(
        // Standard setter calls - lowercase first letter of property
        SetterCallInfo("obj.setName(value)", 4, 18, "name = value"),
        SetterCallInfo("obj.setValue(x)", 4, 15, "value = x"),
        SetterCallInfo("obj.setCount(10)", 4, 16, "count = 10"),
        SetterCallInfo("obj.setEnabled(true)", 4, 20, "enabled = true"),
        SetterCallInfo("obj.setDescription('test')", 4, 26, "description = 'test'"),
        // Acronym setters - preserve uppercase (URL, ID, etc.)
        SetterCallInfo("obj.setURL(url)", 4, 15, "URL = url"),
        SetterCallInfo("obj.setID(id)", 4, 13, "ID = id"),
        SetterCallInfo("obj.setURI(uri)", 4, 15, "URI = uri"),
        // Mixed case after acronym
        SetterCallInfo("obj.setURLString(str)", 4, 21, "URLString = str"),
    )

    // ========================================================================
    // Unit Tests for UnnecessarySetter
    // ========================================================================

    @Test
    fun `setter handler converts setName(value) to name = value`() {
        val content = "obj.setName(value)"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessarySetter",
            message = "Unnecessary setter call. Use property assignment instead.",
            line = 0,
            startChar = 4, // Start of "setName(value)"
            endChar = 18, // End of "setName(value)"
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessarySetter")
        assertNotNull(handler, "UnnecessarySetter handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("name = value", textEdit!!.newText, "Should convert to property assignment")
        assertEquals(0, textEdit.range.start.line)
        assertEquals(4, textEdit.range.start.character)
        assertEquals(0, textEdit.range.end.line)
        assertEquals(18, textEdit.range.end.character)
    }

    @Test
    fun `setter handler preserves case for acronyms like setURL()`() {
        val content = "obj.setURL(url)"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessarySetter",
            message = "Unnecessary setter call. Use property assignment instead.",
            line = 0,
            startChar = 4, // Start of "setURL(url)"
            endChar = 15, // End of "setURL(url)"
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessarySetter")
        assertNotNull(handler, "UnnecessarySetter handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("URL = url", textEdit!!.newText, "Should preserve uppercase for acronyms")
        assertEquals(0, textEdit.range.start.line)
        assertEquals(4, textEdit.range.start.character)
        assertEquals(0, textEdit.range.end.line)
        assertEquals(15, textEdit.range.end.character)
    }

    @Test
    fun `setter handler handles indented setter calls`() {
        val content = "    obj.setName(value)"
        val lines = content.lines()
        val setterStart = content.indexOf("setName(value)")
        val setterEnd = setterStart + "setName(value)".length
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessarySetter",
            message = "Unnecessary setter call. Use property assignment instead.",
            line = 0,
            startChar = setterStart,
            endChar = setterEnd,
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessarySetter")
        assertNotNull(handler, "UnnecessarySetter handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("name = value", textEdit!!.newText, "Should convert to property assignment")
        assertEquals(0, textEdit.range.start.line)
        assertEquals(setterStart, textEdit.range.start.character)
        assertEquals(0, textEdit.range.end.line)
        assertEquals(setterEnd, textEdit.range.end.character)
    }

    @Test
    fun `setter handler handles setID() correctly`() {
        val content = "user.setID(id)"
        val lines = content.lines()
        val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessarySetter",
            message = "Unnecessary setter call. Use property assignment instead.",
            line = 0,
            startChar = 5, // Start of "setID(id)"
            endChar = 14, // End of "setID(id)"
        )

        val handler = FixHandlerRegistry.getHandler("UnnecessarySetter")
        assertNotNull(handler, "UnnecessarySetter handler should be registered")

        val context = FixContext(diagnostic, content, lines, "file:///test.groovy")
        val textEdit = handler!!(context)

        assertNotNull(textEdit, "Handler should produce a TextEdit")
        assertEquals("ID = id", textEdit!!.newText, "Should preserve uppercase for ID")
    }

    @Test
    fun `setter handler returns null for multi-argument setter call`() {
        val handler = requireNotNull(FixHandlerRegistry.getHandler("UnnecessarySetter"))
        val cases = listOf(
            "obj.setFoo(a, b)" to "setFoo(a, b)",
            "obj.setFoo(bar(1, 2), baz)" to "setFoo(bar(1, 2), baz)",
        )

        for ((content, call) in cases) {
            val start = content.indexOf(call)
            val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
                code = "UnnecessarySetter",
                message = "Unnecessary setter call. Use property assignment instead.",
                line = 0,
                startChar = start,
                endChar = start + call.length,
            )
            val textEdit = handler(FixContext(diagnostic, content, content.lines(), "file:///test.groovy"))
            assertNull(textEdit, "Should refuse multi-argument call: $content")
        }
    }

    @Test
    fun `setter handler rewrites single nested call, string, or list argument containing commas`() {
        assertConventionEdit("UnnecessarySetter", "obj.setFoo(bar(1, 2))", 4, 21, "foo = bar(1, 2)")
        assertConventionEdit("UnnecessarySetter", "obj.setFoo(\"a, b\")", 4, 18, "foo = \"a, b\"")
        assertConventionEdit("UnnecessarySetter", "obj.setFoo([1, 2])", 4, 18, "foo = [1, 2]")
    }

    @Test
    fun `setter handler refuses named arguments, chained calls, and value-context calls`() {
        val handler = requireNotNull(FixHandlerRegistry.getHandler("UnnecessarySetter"))
        val unsafeCases = listOf(
            "a.setOpts(k: 1)" to "setOpts(k: 1)",
            "a.setOpts('k': 1)" to "setOpts('k': 1)",
            "a.setOpts(k: cond ? 1 : 2)" to "setOpts(k: cond ? 1 : 2)",
            "b.setN(2).setN(3)" to "setN(2)",
            "b.setN(2)?.toString()" to "setN(2)",
            "b.setN(2)\n    .setN(3)" to "setN(2)",
            "def x = b.setN(2)" to "setN(2)",
            "return b.setN(2)" to "setN(2)",
        )
        for ((content, call) in unsafeCases) {
            val firstLine = content.lines().first()
            val start = firstLine.indexOf(call)
            val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
                code = "UnnecessarySetter",
                message = "Unnecessary setter call. Use property assignment instead.",
                line = 0,
                startChar = start,
                endChar = start + call.length,
            )
            val edit = handler(FixContext(diagnostic, content, content.lines(), "file:///test.groovy"))
            assertNull(edit, "Should refuse unsafe setter rewrite: $content")
        }
    }

    @Test
    fun `setter handler rewrites ternary, elvis, map literal, method reference, and safe index arguments`() {
        assertConventionEdit("UnnecessarySetter", "a.setVal(cond ? 1 : 2)", 2, 22, "val = cond ? 1 : 2")
        assertConventionEdit("UnnecessarySetter", "a.setVal(x ?: 'default')", 2, 24, "val = x ?: 'default'")
        assertConventionEdit("UnnecessarySetter", "a.setMap([k: 1])", 2, 16, "map = [k: 1]")
        assertConventionEdit("UnnecessarySetter", "a.setFn(String::valueOf)", 2, 24, "fn = String::valueOf")
        assertConventionEdit("UnnecessarySetter", "a.setIdx(x?[0])", 2, 15, "idx = x?[0]")
        assertConventionEdit("UnnecessarySetter", "a.setName('foo')", 2, 16, "name = 'foo'")
    }

    // ========================================================================
    // End-to-end tests through real CodeNarc diagnostics and RuleRangeCalculator
    // ========================================================================

    @Test
    fun `unnecessary def and public fixes target the flagged token and consume trailing horizontal whitespace`() {
        val cases = listOf(
            Triple(
                "UnnecessaryDefInVariableDeclaration",
                "def run() { def String x = '1'; x }",
                "def run() { String x = '1'; x }",
            ),
            Triple(
                "UnnecessaryDefInVariableDeclaration",
                "def x = \"def\"; def String y = '1'",
                "def x = \"def\"; String y = '1'",
            ),
            Triple(
                "UnnecessaryDefInVariableDeclaration",
                "log.info('def'); def String x = 'a'",
                "log.info('def'); String x = 'a'",
            ),
            Triple(
                "UnnecessaryPublicModifier",
                "class Demo {\n    public void go() {}\n}",
                "class Demo {\n    void go() {}\n}",
            ),
            Triple(
                "UnnecessaryPublicModifier",
                "class Demo {\n    public\tvoid go() {}\n}",
                "class Demo {\n    void go() {}\n}",
            ),
            Triple(
                "UnnecessaryPublicModifier",
                "class Demo {\n    String scope = 'public'; public void foo() {}\n}",
                "class Demo {\n    String scope = 'public'; void foo() {}\n}",
            ),
            Triple(
                "UnnecessaryGString",
                "def hint = 'Run \"build\" first'; def target = \"build\"",
                "def hint = 'Run \"build\" first'; def target = 'build'",
            ),
            Triple(
                "UnnecessaryGString",
                "def name = 'x'; println \"\${name}: \" + \"caf\\u00e9\"",
                "def name = 'x'; println \"\${name}: \" + 'caf\\u00e9'",
            ),
        )

        val provider = unnecessaryRulesProvider()
        val uri = "file:///test.groovy"
        for ((rule, content, expected) in cases) {
            val diagnostic = provider.analyzeAndGetDiagnostics(content, "Test.groovy")
                .single { it.code.left == rule }
            val action = LintFixAction().createLintFixActions(uri, listOf(diagnostic), content).single()
            val edit = action.edit.changes.getValue(uri).single()

            val index = TextIndex(content)
            val actual = content.replaceRange(
                index.offsetOf(edit.range.start),
                index.offsetOf(edit.range.end),
                edit.newText,
            )

            assertEquals(expected, actual, "$rule on: $content")
        }
    }

    @Test
    fun `def and public handlers refuse necessary def, string literals, and non-keyword fallback ranges`() {
        val defHandler = requireNotNull(FixHandlerRegistry.getHandler("UnnecessaryDefInVariableDeclaration"))
        val necessaryDef = "def run() { 1 }"
        val necessaryDefDiag = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryDefInVariableDeclaration",
            message = "The def keyword is unneeded when a variable is declared with a type",
            line = 0,
            startChar = 0,
            endChar = 3,
        )
        assertNull(defHandler(FixContext(necessaryDefDiag, necessaryDef, necessaryDef.lines(), "file:///test.groovy")))

        val stringDef = "log.info('def'); def String x = 'a'"
        val stringDefDiag = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryDefInVariableDeclaration",
            message = "The def keyword is unneeded when a variable is declared with a type",
            line = 0,
            startChar = 10,
            endChar = 13,
        )
        assertNull(defHandler(FixContext(stringDefDiag, stringDef, stringDef.lines(), "file:///test.groovy")))

        val publicHandler = requireNotNull(FixHandlerRegistry.getHandler("UnnecessaryPublicModifier"))
        val stringPublic = "String scope = 'public'; public void foo() {}"
        val stringPublicDiag = TestDiagnosticFactory.createCodeNarcDiagnostic(
            code = "UnnecessaryPublicModifier",
            message = "The public keyword is unnecessary for methods",
            line = 0,
            startChar = 16,
            endChar = 22,
        )
        assertNull(
            publicHandler(FixContext(stringPublicDiag, stringPublic, stringPublic.lines(), "file:///test.groovy")),
        )
    }

    private fun unnecessaryRulesProvider(): CodeNarcDiagnosticProvider {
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
}

internal fun assertConventionEdit(rule: String, content: String, start: Int, end: Int, newText: String) {
    // A case without the text to remove gives a start of -1
    assertTrue(start >= 0, "Nothing to fix in: $content")
    val diagnostic = TestDiagnosticFactory.createCodeNarcDiagnostic(
        code = rule,
        message = "Unnecessary code",
        line = 0,
        startChar = start,
        endChar = end,
    )
    val handler = checkNotNull(FixHandlerRegistry.getHandler(rule)) { "No handler for $rule: $content" }
    val edit = assertDoesNotThrow(content) {
        handler(FixContext(diagnostic, content, content.lines(), "file:///test.groovy"))
    }
    assertEquals(TextEdit(Range(Position(0, start), Position(0, end)), newText), edit, content)
}
