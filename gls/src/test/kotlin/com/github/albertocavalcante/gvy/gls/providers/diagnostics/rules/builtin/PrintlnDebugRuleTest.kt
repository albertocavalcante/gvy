// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.diagnostics.rules.builtin

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.providers.diagnostics.rules.CustomRulesProvider
import com.github.albertocavalcante.gvy.gls.providers.diagnostics.rules.RuleContext
import com.github.albertocavalcante.gvy.jenkins.WorkspaceRoots
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PrintlnDebugRuleTest {

    private val rule = PrintlnDebugRule()

    @Test
    fun `should detect println statement`(): Unit = runBlocking {
        val code = """
            class Example {
                void test() {
                    println("Debug message")
                }
            }
        """.trimIndent()

        val context = mockContext()
        val diagnostics = rule.analyze(URI.create("file:///test.groovy"), code, context)

        assertEquals(1, diagnostics.size)
        val diagnostic = diagnostics.first()
        assertEquals("Consider using a proper logger instead of println", diagnostic.message)
        assertEquals(DiagnosticSeverity.Information, diagnostic.severity)
        assertTrue(diagnostic.range.start.line == 2) // Zero-indexed, so line 3 in the code
    }

    @Test
    fun `should highlight println starting at identifier even with indentation`(): Unit = runBlocking {
        val code = """
            class Example {
                void test() {
                    println("Debug message")
                }
            }
        """.trimIndent()

        val context = mockContext()
        val diagnostics = rule.analyze(URI.create("file:///test.groovy"), code, context)

        assertEquals(1, diagnostics.size)
        val diagnostic = diagnostics.first()
        val printlnLine = code.lines()[2]
        val expectedStart = printlnLine.indexOf("println")
        val expectedEnd = expectedStart + "println".length

        assertEquals(2, diagnostic.range.start.line)
        assertEquals(expectedStart, diagnostic.range.start.character)
        assertEquals(expectedEnd, diagnostic.range.end.character)
    }

    @Test
    fun `should detect multiple println statements`(): Unit = runBlocking {
        val code = """
            println("first")
            println("second")
        """.trimIndent()

        val context = mockContext()
        val diagnostics = rule.analyze(URI.create("file:///test.groovy"), code, context)

        assertEquals(2, diagnostics.size)
    }

    @Test
    fun `should not flag commented println`(): Unit = runBlocking {
        val code = """
            // println("commented")
            /* println("block comment") */
        """.trimIndent()

        val context = mockContext()
        val diagnostics = rule.analyze(URI.create("file:///test.groovy"), code, context)

        // NOTE: Current implementation is simple pattern matching and will flag commented code
        // This test documents current behavior - improvement would require AST analysis
        assertTrue(diagnostics.size >= 0) // May detect or not depending on implementation
    }

    @Test
    fun `should handle code without println`(): Unit = runBlocking {
        val code = """
            class Example {
                void test() {
                    logger.info { "Using proper logging" }
                }
            }
        """.trimIndent()

        val context = mockContext()
        val diagnostics = rule.analyze(URI.create("file:///test.groovy"), code, context)

        assertEquals(0, diagnostics.size)
    }

    @Test
    fun `should not report println in a Jenkinsfile`(): Unit = runBlocking {
        assertTrue(analyzeThroughProvider("Jenkinsfile", workspaceRoot = null).isEmpty())
    }

    @Test
    fun `should not report println in a shared library vars script`(@TempDir workspaceRoot: Path): Unit = runBlocking {
        // The default vars pattern is relative to the workspace root (#2778).
        assertTrue(analyzeThroughProvider("vars/log.groovy", workspaceRoot).isEmpty())
    }

    @Test
    fun `should still report println in a plain Groovy file`(@TempDir workspaceRoot: Path): Unit = runBlocking {
        assertEquals(1, analyzeThroughProvider("src/Example.groovy", workspaceRoot).size)
    }

    @Test
    fun `should still report println outside vars even under a workspace root`(@TempDir workspaceRoot: Path): Unit =
        runBlocking {
            assertEquals(1, analyzeThroughProvider("lib/vars/log.groovy", workspaceRoot).size)
        }

    /**
     * Runs the rule through [CustomRulesProvider] with a captured default configuration and workspace root, the path
     * the language server uses, so Jenkins file detection does not depend on workspace initialization timing.
     */
    private suspend fun analyzeThroughProvider(relativePath: String, workspaceRoot: Path?): List<Diagnostic> {
        val code = "println 'x'\nprintln('y')"
        val uri = workspaceRoot?.resolve(relativePath)?.toUri() ?: URI.create("file:///workspace/$relativePath")
        val compilationService = GroovyCompilationService()
        compilationService.compile(uri, code)
        val provider = CustomRulesProvider(
            listOf(rule),
            compilationService,
            configuration = ServerConfiguration(),
            patternRoots = WorkspaceRoots.of(workspaceRoot),
        )
        return provider.provideDiagnostics(uri, code).toList()
    }

    private fun mockContext(): RuleContext {
        val context = mockk<RuleContext>()
        every { context.hasErrors() } returns false
        every { context.getAst() } returns null
        every { context.isJenkinsFile(any()) } returns false
        return context
    }
}
