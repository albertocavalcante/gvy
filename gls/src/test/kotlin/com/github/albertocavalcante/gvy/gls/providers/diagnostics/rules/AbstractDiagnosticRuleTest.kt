// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.diagnostics.rules

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AbstractDiagnosticRuleTest {

    @Test
    fun `should execute rule when no errors`(): Unit = runBlocking {
        val rule = object : AbstractDiagnosticRule() {
            override val id = "test-rule"
            override val description = "Test rule"

            override suspend fun analyzeImpl(uri: URI, content: String, context: RuleContext) =
                listOf(diagnostic(0, 0, 5, "Test diagnostic"))
        }

        val context = mockk<RuleContext>()
        every { context.hasErrors() } returns false

        val diagnostics = rule.analyze(URI.create("file:///test.groovy"), "test", context)

        assertEquals(1, diagnostics.size)
        assertEquals("Test diagnostic", diagnostics.first().message)
    }

    @Test
    fun `should skip analysis when errors exist and rule does not allow errored code`(): Unit = runBlocking {
        val rule = object : AbstractDiagnosticRule() {
            override val id = "test-rule"
            override val description = "Test rule"

            override suspend fun analyzeImpl(uri: URI, content: String, context: RuleContext) =
                listOf(diagnostic(0, 0, 5, "Should not appear"))
        }

        val context = mockk<RuleContext>()
        every { context.hasErrors() } returns true

        val diagnostics = rule.analyze(URI.create("file:///test.groovy"), "test", context)

        assertTrue(diagnostics.isEmpty())
    }

    @Test
    fun `should run analysis when errors exist but rule allows errored code`(): Unit = runBlocking {
        val rule = object : AbstractDiagnosticRule() {
            override val id = "test-rule"
            override val description = "Test rule"

            override fun allowsErroredCode() = true

            override suspend fun analyzeImpl(uri: URI, content: String, context: RuleContext) =
                listOf(diagnostic(0, 0, 5, "Runs despite errors"))
        }

        val context = mockk<RuleContext>()
        every { context.hasErrors() } returns true

        val diagnostics = rule.analyze(URI.create("file:///test.groovy"), "test", context)

        assertEquals(1, diagnostics.size)
        assertEquals("Runs despite errors", diagnostics.first().message)
    }

    @Test
    fun `ordinary rule failures preserve their identity`(): Unit = runBlocking {
        val failure = IllegalStateException("Test exception")
        val rule = object : AbstractDiagnosticRule() {
            override val id = "test-rule"
            override val description = "Test rule"

            override suspend fun analyzeImpl(uri: URI, content: String, context: RuleContext): List<Diagnostic> =
                throw failure
        }

        val context = mockk<RuleContext>()
        every { context.hasErrors() } returns false

        assertSame(
            failure,
            assertFailsWith<IllegalStateException> {
                rule.analyze(URI.create("file:///test.groovy"), "test", context)
            },
        )
    }

    @Test
    fun `fatal rule failures preserve their identity`(): Unit = runBlocking {
        val failure = LinkageError("Rule linkage failed")
        val rule = object : AbstractDiagnosticRule() {
            override val id = "fatal-rule"
            override val description = "Fatal rule"
            override suspend fun analyzeImpl(uri: URI, content: String, context: RuleContext): List<Diagnostic> =
                throw failure
        }
        val context = mockk<RuleContext>()
        every { context.hasErrors() } returns false

        assertSame(
            failure,
            assertFailsWith<LinkageError> {
                rule.analyze(URI.create("file:///test.groovy"), "test", context)
            },
        )
    }

    @Test
    fun `should rethrow cancellation exceptions`() {
        val rule = object : AbstractDiagnosticRule() {
            override val id = "test-rule"
            override val description = "Test rule"

            override suspend fun analyzeImpl(uri: URI, content: String, context: RuleContext): List<Diagnostic> =
                throw CancellationException("Cancelled")
        }

        val context = mockk<RuleContext>()
        every { context.hasErrors() } returns false

        assertFailsWith<CancellationException> {
            runBlocking { rule.analyze(URI.create("file:///test.groovy"), "test", context) }
        }
    }

    @Test
    fun `should create diagnostic with correct properties`() {
        val rule = object : AbstractDiagnosticRule() {
            override val id = "test-rule"
            override val description = "Test rule"
            override val defaultSeverity = DiagnosticSeverity.Error

            override suspend fun analyzeImpl(uri: URI, content: String, context: RuleContext) =
                listOf(diagnostic(1, 5, 10, "Test message"))
        }

        runBlocking {
            val context = mockk<RuleContext>()
            every { context.hasErrors() } returns false

            val diagnostics = rule.analyze(URI.create("file:///test.groovy"), "test", context)
            val diagnostic = diagnostics.first()

            assertEquals(1, diagnostic.range.start.line)
            assertEquals(5, diagnostic.range.start.character)
            assertEquals(1, diagnostic.range.end.line)
            assertEquals(10, diagnostic.range.end.character)
            assertEquals("Test message", diagnostic.message)
            assertEquals(DiagnosticSeverity.Error, diagnostic.severity)
            assertEquals("groovy-lsp", diagnostic.source)
            assertEquals("H:test-rule", diagnostic.code.left)
        }
    }

    @Test
    fun `should create multi-line diagnostic`() {
        val rule = object : AbstractDiagnosticRule() {
            override val id = "test-rule"
            override val description = "Test rule"

            override suspend fun analyzeImpl(uri: URI, content: String, context: RuleContext) =
                listOf(diagnostic(Range(Position(0, 0), Position(2, 10)), "Multi-line"))
        }

        runBlocking {
            val context = mockk<RuleContext>()
            every { context.hasErrors() } returns false

            val diagnostics = rule.analyze(URI.create("file:///test.groovy"), "test", context)
            val diagnostic = diagnostics.first()

            assertEquals(0, diagnostic.range.start.line)
            assertEquals(0, diagnostic.range.start.character)
            assertEquals(2, diagnostic.range.end.line)
            assertEquals(10, diagnostic.range.end.character)
        }
    }

    @Test
    fun `findPatternMatches skips inline and multi-line block comments but keeps code after closing delimiter`(): Unit =
        runBlocking {
            val tokenPattern = Regex("""\btoken\b""")
            val rule = object : AbstractDiagnosticRule() {
                override val id = "test-rule"
                override val description = "Test rule"

                override suspend fun analyzeImpl(uri: URI, content: String, context: RuleContext) =
                    diagnosticsFromPattern(
                        content,
                        tokenPattern,
                        { "found" },
                        options = PatternMatchOptions(excludeComments = true),
                    )
            }

            val code = """
                // token in line comment
                /* token in inline block comment */
                /*
                   token in multi-line block comment
                */ token
                val url = "/* not a comment */"; token
            """.trimIndent()

            val context = mockk<RuleContext>()
            every { context.hasErrors() } returns false

            val diagnostics = rule.analyze(URI.create("file:///test.groovy"), code, context)

            assertEquals(listOf(4, 5), diagnostics.map { it.range.start.line })
        }

    @Test
    fun `findPatternMatches ignores block comment markers inside triple-quoted strings`(): Unit = runBlocking {
        val printlnPattern = Regex("""\bprintln\b""")
        val commentOnlyRule = object : AbstractDiagnosticRule() {
            override val id = "test-rule"
            override val description = "Test rule"

            override suspend fun analyzeImpl(uri: URI, content: String, context: RuleContext) = diagnosticsFromPattern(
                content = content,
                pattern = printlnPattern,
                messageProvider = { "found" },
                options = PatternMatchOptions(excludeComments = true, excludeStrings = false),
            )
        }
        val codeOnlyRule = object : AbstractDiagnosticRule() {
            override val id = "test-rule-strings"
            override val description = "Test rule excluding strings"

            override suspend fun analyzeImpl(uri: URI, content: String, context: RuleContext) = diagnosticsFromPattern(
                content = content,
                pattern = printlnPattern,
                messageProvider = { "found" },
                options = PatternMatchOptions(excludeComments = true, excludeStrings = true),
            )
        }

        val code = "def s = \"\"\"\n/*\nprintln(\"inside\")\n\"\"\"\nprintln(\"x\")"

        val context = mockk<RuleContext>()
        every { context.hasErrors() } returns false

        val commentOnlyDiagnostics = commentOnlyRule.analyze(URI.create("file:///test.groovy"), code, context)
        val codeOnlyDiagnostics = codeOnlyRule.analyze(URI.create("file:///test.groovy"), code, context)

        assertEquals(listOf(2, 4), commentOnlyDiagnostics.map { it.range.start.line })
        assertEquals(listOf(4), codeOnlyDiagnostics.map { it.range.start.line })
    }
}
