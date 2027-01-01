// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParserRange
import com.github.albertocavalcante.nativeapi.ParserSeverity
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyntaxDiagnosticTest {
    private fun diagnostic(source: String) = GroovyParserFacade().parse(
        ParseRequest(uri = URI.create("file:///Test.groovy"), content = source),
    ).diagnostics.first()

    @Test
    fun `incomplete imports and packages identify the missing name`() {
        val examples = listOf(
            "import" to "Incomplete import: expected an import name.",
            "import /* comment */" to "Incomplete import: expected an import name.",
            "import static" to "Incomplete import: expected an import name.",
            "import groovy.transform.\n" to "Incomplete import: expected a name or '*' after '.'.",
            "import java.util.List as" to "Incomplete import: expected an alias after 'as'.",
            "import /* comment\n continued */ demo." to "Incomplete import: expected a name or '*' after '.'.",
            "import demo.\\\nName." to "Incomplete import: expected a name or '*' after '.'.",
            "package" to "Incomplete package declaration: expected a package name.",
            "package demo." to "Incomplete package declaration: expected a name after '.'.",
        )
        for ((source, expected) in examples) {
            val diagnostic = diagnostic(source)
            assertEquals(expected, diagnostic.message, source)
            assertTrue(diagnostic.code != "syntax-error", source)
        }
    }

    @Test
    fun `later GStrings do not hide an incomplete import`() {
        val diagnostic = diagnostic("import demo.\nprintln(\"$" + "name\")")
        assertEquals("incomplete-import", diagnostic.code)
    }

    @Test
    fun `import text inside interpolation is not treated as a declaration`() {
        val diagnostic = diagnostic("println(\"$" + "{\nimport demo.\n}\")")
        assertEquals("syntax-error", diagnostic.code)
    }

    @Test
    fun `trailing dot range uses UTF-16 columns with CRLF`() {
        val diagnostic = diagnostic("// 😀\r\nimport groovy.transform.\r\n")
        assertEquals("Incomplete import: expected a name or '*' after '.'.", diagnostic.message)
        assertEquals(1, diagnostic.range.start.line)
        assertEquals(23, diagnostic.range.start.character)
        assertEquals(24, diagnostic.range.end.character)
    }

    @Test
    fun `syntax error after a bare CR uses the editor line`() {
        val diagnostic = diagnostic("def a = 1\rprintln(1,,2)")
        assertEquals("syntax-error", diagnostic.code)
        assertEquals(1, diagnostic.range.start.line)
        assertEquals(1, diagnostic.range.end.line)
        assertEquals(7, diagnostic.range.start.character)
        assertEquals(8, diagnostic.range.end.character)
    }

    @Test
    fun `an unrelated error does not reuse a preceding import`() {
        val diagnostic = diagnostic("import java.util.List\nprintln(]\n")
        assertEquals("mismatched-delimiter", diagnostic.code)
    }

    @Test
    fun `malformed import paths keep the compiler diagnostic`() {
        for (source in listOf("import demo + .", "import demo..", "import demo. as")) {
            val result = GroovyParserFacade().parse(ParseRequest(URI.create("file:///Test.groovy"), source))
            assertTrue(result.diagnostics.none { it.code == "incomplete-import" }, source)
        }
    }

    @Test
    fun `valid imports do not produce incomplete diagnostics`() {
        for (source in listOf("import java.util.List as Things", "import static java.lang.Math.*")) {
            val result = GroovyParserFacade().parse(ParseRequest(URI.create("file:///Test.groovy"), source))
            assertTrue(result.diagnostics.none { it.code == "incomplete-import" }, source)
        }
    }

    @Test
    fun `expression coordinates count supplementary characters as UTF-16`() {
        val source = "'😀'; def x = )"
        val diagnostic = diagnostic(source)
        assertEquals(source.indexOf('='), diagnostic.range.start.character)
        assertTrue(diagnostic.range.end.character <= source.length)
    }

    @Test
    fun `incomplete lexer coverage does not borrow an import`() {
        val other = diagnostic("def x = 'unterminated import demo.")
        assertEquals("syntax-error", other.code)
    }

    @Test
    fun `fallback messages do not duplicate compiler coordinates`() {
        val diagnostic = diagnostic("println(1,,2)")
        assertEquals("syntax-error", diagnostic.code)
        assertTrue(!diagnostic.message.contains(" @ line "), diagnostic.message)
    }

    private fun parseNamed(uri: String, source: String) =
        GroovyParserFacade().parse(ParseRequest(uri = URI.create(uri), content = source)).diagnostics

    @Test
    fun `script and class name clash narrows to class name without leaking file path`() {
        val source = """
            class Greeter {
                String firstName
                String lastName
                String greet() { "Hello ${'$'}firstName ${'$'}lastName" }
            }
            println new Greeter(firstName: "a", lastName: "b").greet()
        """.trimIndent()
        assertTrue(source.indexOf('}') > 80, "Class body should exceed generic 80-char fallback cap")

        val diagnostic = parseNamed("file:///workspace/secret/Greeter.groovy", source).single()
        assertEquals(ParserSeverity.ERROR, diagnostic.severity)
        assertEquals("duplicate-class", diagnostic.code)
        assertEquals(ParserRange.singleLine(0, 6, 13), diagnostic.range)
        assertTrue("Greeter" in diagnostic.message, diagnostic.message)
        assertTrue("script" in diagnostic.message.lowercase(), diagnostic.message)
        assertFalse("/workspace/secret" in diagnostic.message, diagnostic.message)
        assertFalse("Greeter.groovy" in diagnostic.message, diagnostic.message)
    }

    @Test
    fun `script and class name clash handles loose code before and after and loose methods`() {
        val cases = listOf(
            "println 1\nclass Greeter {}" to 1,
            "class Greeter {}\ndef helper() { 1 }" to 0,
            "def helper() { 1 }\nclass Greeter {}" to 1,
        )
        for ((source, expectedLine) in cases) {
            val diagnostic = parseNamed("file:///Greeter.groovy", source).single()
            assertEquals("duplicate-class", diagnostic.code, source)
            assertEquals(ParserRange.singleLine(expectedLine, 6, 13), diagnostic.range, source)
        }
    }

    @Test
    fun `script field declaration clashing with class narrows to class name`() {
        val source = """
            import groovy.transform.Field
            @Field int count = 1
            class Greeter {}
        """.trimIndent()

        val diagnostic = parseNamed("file:///Greeter.groovy", source).single()
        assertEquals("duplicate-class", diagnostic.code)
        assertEquals(ParserRange.singleLine(2, 6, 13), diagnostic.range)
    }

    @Test
    fun `script name clash narrows to type name for all type declaration keywords`() {
        val declarations = listOf(
            "class Greeter {}",
            "interface Greeter {}",
            "enum Greeter { ONE }",
            "trait Greeter {}",
            "@interface Greeter {}",
            "record Greeter(int x) {}",
        )
        for (declaration in declarations) {
            val source = "$declaration\nprintln 1\n"
            val nameStart = declaration.indexOf("Greeter")
            val diagnostic = parseNamed("file:///Greeter.groovy", source).single()
            assertEquals("duplicate-class", diagnostic.code, declaration)
            assertEquals(
                ParserRange.singleLine(0, nameStart, nameStart + "Greeter".length),
                diagnostic.range,
                declaration,
            )
        }
    }

    @Test
    fun `script name clash scans past annotations and modifiers to find the type name`() {
        val source = """
            @SuppressWarnings("class Greeter")
            @Deprecated
            public final class Greeter {}
            println 1
        """.trimIndent()
        val line2 = source.lines()[2]
        val nameStart = line2.indexOf("Greeter")

        val diagnostic = parseNamed("file:///Greeter.groovy", source).single()
        assertEquals("duplicate-class", diagnostic.code)
        assertEquals(ParserRange.singleLine(2, nameStart, nameStart + "Greeter".length), diagnostic.range)
    }

    @Test
    fun `script name clash matches simple name token for packaged classes`() {
        val source = """
            package demo
            @Deprecated
            class Greeter {}
            println 1
        """.trimIndent()

        val diagnostic = parseNamed("file:///demo/Greeter.groovy", source).single()
        assertEquals("duplicate-class", diagnostic.code)
        assertEquals(ParserRange.singleLine(2, 6, 13), diagnostic.range)
        assertTrue("demo.Greeter" in diagnostic.message, diagnostic.message)
        assertFalse("Greeter.groovy" in diagnostic.message, diagnostic.message)
    }

    @Test
    fun `ordinary duplicate classes stay unrefined even alongside a script clash`() {
        val pureDuplicate = parseNamed("file:///Greeter.groovy", "class Greeter {}\nclass Greeter {}").single()
        assertEquals("syntax-error", pureDuplicate.code)
        assertFalse("script" in pureDuplicate.message.lowercase(), pureDuplicate.message)

        val mixed = parseNamed("file:///Greeter.groovy", "println 1\nclass Greeter {}\nclass Greeter {}")
        assertEquals(2, mixed.size, mixed.toString())

        val scriptClash = mixed[0]
        assertEquals("duplicate-class", scriptClash.code)
        assertEquals(ParserRange.singleLine(1, 6, 13), scriptClash.range)
        assertTrue("script" in scriptClash.message.lowercase(), scriptClash.message)

        val explicitDuplicate = mixed[1]
        assertEquals("syntax-error", explicitDuplicate.code)
        assertEquals(ParserRange.singleLine(2, 0, 16), explicitDuplicate.range)
        assertFalse("script" in explicitDuplicate.message.lowercase(), explicitDuplicate.message)
    }

    @Test
    fun `class only file with or without trailing blank lines has no script clash error`() {
        val plain = "class Greeter {\n  String name\n}"
        val withBlanks = "$plain\n\n\n"
        assertTrue(parseNamed("file:///Greeter.groovy", plain).isEmpty())
        assertTrue(parseNamed("file:///Greeter.groovy", withBlanks).isEmpty())
    }
}
