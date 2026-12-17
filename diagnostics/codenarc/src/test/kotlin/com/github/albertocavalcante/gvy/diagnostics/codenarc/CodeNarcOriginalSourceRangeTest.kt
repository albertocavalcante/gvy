// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.gvy.diagnostics.api.CompilationAccessor
import com.github.albertocavalcante.gvy.diagnostics.api.DiagnosticConfiguration
import com.github.albertocavalcante.gvy.diagnostics.api.WorkspaceContext
import io.mockk.every
import io.mockk.mockk
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.Phases
import org.codenarc.results.Results
import org.codenarc.rule.Rule
import org.codenarc.rule.Violation
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.net.URI
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CodeNarcOriginalSourceRangeTest {
    companion object {
        @JvmStatic
        fun stringCases(): List<Arguments> = listOf(
            Arguments.of("    ", "Hello, World!"),
            Arguments.of("\t\t", "Hello, World!"),
            Arguments.of("    ", "Hello, 😀 World!"),
        )

        @JvmStatic
        fun astCases(): List<Arguments> = listOf(
            Arguments.of("    class badname { def run() { 1 } }\n", "ClassName", "badname", 0),
            Arguments.of("class Demo {\n    def BadName() { 1 }\n}\n", "MethodName", "BadName", 1),
            Arguments.of("class Demo {\n    private String BAD = 'hello'\n}\n", "FieldName", "BAD", 1),
            Arguments.of(
                "class Demo {\n    def run() {\n        def abandoned = 1\n    }\n}\n",
                "UnusedVariable",
                "abandoned",
                2,
            ),
            Arguments.of(
                "    import java.util.concurrent.TimeUnit\nclass Demo { def run() { 1 } }\n",
                "UnusedImport",
                "TimeUnit",
                0,
            ),
        )
    }

    private val context = object : WorkspaceContext {
        override val root: Path? = null
        override fun getConfiguration(): DiagnosticConfiguration = object : DiagnosticConfiguration {
            override val isEnabled = true
            override val propertiesFile: String? = null
            override val autoDetectConfig = false
        }
    }
    private val resolver = object : RulesetResolver {
        override fun resolve(context: WorkspaceContext): RulesetConfiguration = RulesetConfiguration(
            rulesetContent = "ruleset { ruleset('rulesets/unnecessary.xml') }",
            propertiesFile = null,
            source = "source-range-regression",
        )
    }

    @ParameterizedTest
    @MethodSource("stringCases")
    fun `real CodeNarc string warnings cover original source after indentation and Unicode`(
        prefix: String,
        text: String,
    ) {
        val literal = "\"$text\""
        val line = prefix + "println $literal"
        val source = "class Greeter {\n    def run() {\n$line\n    }\n}\n"
        val diagnostics = realProvider().analyzeAndGetDiagnostics(source, "Greeter.groovy")
        val diagnostic = diagnostics.single { it.code.left == "UnnecessaryGString" }
        val start = line.indexOf('"')
        assertEquals(Range(Position(2, start), Position(2, line.length)), diagnostic.range)
        assertEquals(literal, line.substring(diagnostic.range.start.character, diagnostic.range.end.character))
        assertEquals(DiagnosticSeverity.Information, diagnostic.severity)
        assertEquals("CodeNarc", diagnostic.source)
        assertTrue(diagnostic.message.contains(text))
        assertEquals(prefix + "println $literal", source.lines()[2])
    }

    @Test
    fun `real CodeNarc return warning covers the keyword rather than indentation with CRLF`() {
        val line = "        return 'hello'"
        val source = "class Greeter {\r\n    String greet() {\r\n$line\r\n    }\r\n}\r\n"
        val diagnostic = realProvider().analyzeAndGetDiagnostics(source, "Greeter.groovy")
            .single { it.code.left == "UnnecessaryReturnKeyword" }
        assertEquals(Range(Position(2, 8), Position(2, 14)), diagnostic.range)
        assertEquals("return", line.substring(diagnostic.range.start.character, diagnostic.range.end.character))
        assertEquals(DiagnosticSeverity.Information, diagnostic.severity)
    }

    @Test
    fun `trailing whitespace uses original columns even when CodeNarc strips indentation`() {
        val line = "    println 'hello'   "
        val violation = violation("TrailingWhitespace", line.trimStart(), "Line ends with whitespace characters")
        val diagnostic = stubProvider(violation).analyzeAndGetDiagnostics(line, "Hello.groovy").single()
        assertEquals(Range(Position(0, line.length - 3), Position(0, line.length)), diagnostic.range)
        assertEquals("   ", line.substring(diagnostic.range.start.character, diagnostic.range.end.character))
        assertEquals("TrailingWhitespace", diagnostic.code.left)
    }

    @Test
    fun `indentation warnings underline actual whitespace when snippet has none`() {
        val line = "   println 'hello'"
        val violation = violation("Indentation", line.trimStart(), "Incorrect indentation")
        val diagnostic = stubProvider(violation).analyzeAndGetDiagnostics(line, "Hello.groovy").single()
        assertEquals(Range(Position(0, 0), Position(0, 3)), diagnostic.range)
    }

    @Test
    fun `unindented source remains correctly positioned`() {
        val line = "println \"Hello, World!\""
        val violation =
            violation("UnnecessaryGString", line, "The String 'Hello, World!' can be wrapped in single quotes")
        val diagnostic = stubProvider(violation).analyzeAndGetDiagnostics(line, "Hello.groovy").single()
        assertEquals(Range(Position(0, 8), Position(0, line.length)), diagnostic.range)
    }

    @Test
    fun `legacy helper still accepts standalone CodeNarc snippets`() {
        val line = "println \"Hello, World!\""
        val violation =
            violation("UnnecessaryGString", line, "The String 'Hello, World!' can be wrapped in single quotes")
        assertEquals(8 to line.length, RuleRangeCalculator.calculateRange(violation, "unrelated legacy fallback"))
    }

    @ParameterizedTest
    @MethodSource("astCases")
    fun `AST-backed CodeNarc diagnostics use the original line too`(
        source: String,
        rule: String,
        identifier: String,
        line: Int,
    ) {
        val unit = CompilationUnit().apply {
            addSource("CodeNarcRanges.groovy", source)
            compile(Phases.CONVERSION)
        }
        val uri = URI.create("file:///CodeNarcRanges.groovy")
        val accessor = CompilationAccessor { requested ->
            assertEquals(uri, requested)
            unit.ast.modules.single()
        }
        val namingResolver = object : RulesetResolver {
            override fun resolve(context: WorkspaceContext): RulesetConfiguration = RulesetConfiguration(
                rulesetContent = """
                    ruleset {
                        ruleset('rulesets/naming.xml')
                        ruleset('rulesets/unused.xml')
                        ruleset('rulesets/imports.xml')
                    }
                """.trimIndent(),
                propertiesFile = null,
                source = "ast-source-range-regression",
            )
        }
        val provider = CodeNarcDiagnosticProvider(context, accessor, namingResolver, DefaultCodeAnalyzer())
        val diagnostic = provider.analyzeAndGetDiagnostics(source, "CodeNarcRanges.groovy", uri)
            .single { it.code.left == rule }
        val originalLine = source.lines()[line]
        val start = originalLine.indexOf(identifier)
        assertTrue(start >= 0)
        assertEquals(Range(Position(line, start), Position(line, start + identifier.length)), diagnostic.range)
        assertEquals(
            identifier,
            originalLine.substring(diagnostic.range.start.character, diagnostic.range.end.character),
        )
    }

    @Test
    fun `missing class opening blank line is anchored on the class brace not the first member`() {
        val source = "package demo\n\nclass Release {\n    String tag() {\n        return 'x'\n    }\n}\n"
        val diagnostics = formattingProvider().analyzeAndGetDiagnostics(source, "Release.groovy")
        val diagnostic = diagnostics.single { it.code.left == "ClassStartsWithBlankLine" }
        assertEquals(Range(Position(2, 14), Position(2, 15)), diagnostic.range)
        assertEquals("{", source.lines()[2].substring(14, 15))
        assertEquals(DiagnosticSeverity.Information, diagnostic.severity)
        // Other rules keep their own anchors: the return keyword is still reported on its own line.
        val returnRange = diagnostics.single { it.code.left == "UnnecessaryReturnKeyword" }.range
        assertEquals(Range(Position(4, 8), Position(4, 14)), returnRange)
    }

    @Test
    fun `class opening anchor ignores a trailing comment and an unindented first member`() {
        val source = "class Release { // opens { here\nString tag() { 'x' }\n}\n"
        val diagnostic = formattingProvider().analyzeAndGetDiagnostics(source, "Release.groovy")
            .single { it.code.left == "ClassStartsWithBlankLine" }
        assertEquals(Range(Position(0, 14), Position(0, 15)), diagnostic.range)
    }

    @Test
    fun `class header with two opening braces keeps the original range on the reported line`() {
        val source = "class Foo { void m() {\n        println 'x'\n    }\n}\n"
        val diagnostic = formattingProvider().analyzeAndGetDiagnostics(source, "Foo.groovy")
            .single { it.code.left == "ClassStartsWithBlankLine" }
        assertEquals(Range(Position(1, 8), Position(1, 15)), diagnostic.range)
    }

    @Test
    fun `class with a real opening blank line has no ClassStartsWithBlankLine diagnostic`() {
        val source = "class Release {\n\n    String tag() {\n        return 'x'\n    }\n}\n"
        val diagnostics = formattingProvider().analyzeAndGetDiagnostics(source, "Release.groovy")
        assertTrue(diagnostics.none { it.code.left == "ClassStartsWithBlankLine" })
    }

    @Test
    fun `an opening blank line forbidden by configuration keeps the blank line anchor`() {
        val source = "class Release {\n\n    String tag() { 'x' }\n}\n"
        val provider = providerFor("ruleset {\n ClassStartsWithBlankLine {\n  blankLineRequired = false\n }\n}")
        val diagnostic = provider.analyzeAndGetDiagnostics(source, "Release.groovy")
            .single { it.code.left == "ClassStartsWithBlankLine" }
        assertTrue(source.lines()[diagnostic.range.start.line].isBlank())
        assertEquals(Range(Position(1, 0), Position(1, 0)), diagnostic.range)
    }

    @Test
    fun `single line inner class stays on its line while the outer missing blank line anchors on the brace`() {
        val source = "class Outer {\n    class Inner {}\n}\n"
        val provider = providerFor(
            "ruleset {\n ClassStartsWithBlankLine {\n  ignoreSingleLineClasses = false\n }\n}",
        )
        val diagnostics = provider.analyzeAndGetDiagnostics(source, "Outer.groovy")
            .filter { it.code.left == "ClassStartsWithBlankLine" }
        val inner = diagnostics.single { it.message == "Single line classes are not allowed" }
        val outer = diagnostics.single {
            it.message == "Class does not start with a blank line after the opening brace"
        }
        assertEquals(1, inner.range.start.line)
        assertEquals(1, inner.range.end.line)
        assertEquals(Range(Position(0, 12), Position(0, 13)), outer.range)
        assertEquals("{", source.lines()[0].substring(12, 13))
    }

    private fun formattingProvider(): CodeNarcDiagnosticProvider =
        providerFor("ruleset {\n ruleset('rulesets/formatting.xml')\n ruleset('rulesets/unnecessary.xml')\n}")

    private fun providerFor(ruleset: String): CodeNarcDiagnosticProvider {
        val formattingResolver = object : RulesetResolver {
            override fun resolve(context: WorkspaceContext): RulesetConfiguration = RulesetConfiguration(
                rulesetContent = ruleset,
                propertiesFile = null,
                source = "class-opening-anchor-regression",
            )
        }
        return CodeNarcDiagnosticProvider(
            workspaceContext = context,
            rulesetResolver = formattingResolver,
            codeAnalyzer = DefaultCodeAnalyzer(),
        )
    }

    private fun realProvider(): CodeNarcDiagnosticProvider = CodeNarcDiagnosticProvider(
        workspaceContext = context,
        rulesetResolver = resolver,
        codeAnalyzer = DefaultCodeAnalyzer(),
    )

    private fun violation(name: String, snippet: String, message: String): Violation {
        val rule = mockk<Rule>()
        every { rule.name } returns name
        every { rule.priority } returns 3
        return mockk<Violation>().also {
            every { it.rule } returns rule
            every { it.lineNumber } returns 1
            every { it.sourceLine } returns snippet
            every { it.message } returns message
        }
    }

    private fun stubProvider(violation: Violation): CodeNarcDiagnosticProvider {
        val results = mockk<Results>()
        every { results.children } returns emptyList()
        every { results.violations } returns listOf(violation)
        val analyzer = object : CodeAnalyzer {
            override fun analyze(
                sourceCode: String,
                fileName: String,
                rulesetContent: String,
                propertiesFile: String?,
            ): Results = results
        }
        return CodeNarcDiagnosticProvider(context, rulesetResolver = resolver, codeAnalyzer = analyzer)
    }
}
