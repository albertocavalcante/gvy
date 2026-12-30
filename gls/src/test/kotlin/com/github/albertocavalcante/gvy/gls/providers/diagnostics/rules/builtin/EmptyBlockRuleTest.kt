// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.diagnostics.rules.builtin

import com.github.albertocavalcante.gvy.gls.providers.diagnostics.rules.RuleContext
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.DiagnosticSeverity
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals

class EmptyBlockRuleTest {

    private val rule = EmptyBlockRule()

    @Test
    fun `should detect empty block`(): Unit = runBlocking {
        val code = """
            class Example {
                void test() {}
            }
        """.trimIndent()

        val context = mockContext()
        val diagnostics = rule.analyze(URI.create("file:///test.groovy"), code, context)

        assertEquals(1, diagnostics.size)
        val diagnostic = diagnostics.first()
        assertEquals("Empty block found - consider removing or adding implementation", diagnostic.message)
        assertEquals(DiagnosticSeverity.Hint, diagnostic.severity)
    }

    @Test
    fun `should detect multiple empty blocks`(): Unit = runBlocking {
        val code = """
            class Example {
                void test1() {}
                void test2() {}
            }
        """.trimIndent()

        val context = mockContext()
        val diagnostics = rule.analyze(URI.create("file:///test.groovy"), code, context)

        assertEquals(2, diagnostics.size)
    }

    @Test
    fun `should not flag non-empty blocks`(): Unit = runBlocking {
        val code = """
            class Example {
                void test() {
                    println("Not empty")
                }
            }
        """.trimIndent()

        val context = mockContext()
        val diagnostics = rule.analyze(URI.create("file:///test.groovy"), code, context)

        assertEquals(0, diagnostics.size)
    }

    @Test
    fun `should not flag empty block in comment`(): Unit = runBlocking {
        val code = """
            // This is a comment with {}
            class Example {
                void test() {
                    x = 1
                }
            }
        """.trimIndent()

        val context = mockContext()
        val diagnostics = rule.analyze(URI.create("file:///test.groovy"), code, context)

        assertEquals(0, diagnostics.size)
    }

    @Test
    fun `should not flag empty braces in SLF4J log format strings`(): Unit = runBlocking {
        val code = """
            class Example {
                void logEvents(def log, int count, String id, Object payload) {
                    log.info("Processed {} items", count)
                    log.debug("User ${'$'}id sent {}", payload)
                }
            }
        """.trimIndent()

        val context = mockContext()
        val diagnostics = rule.analyze(URI.create("file:///test.groovy"), code, context)

        assertEquals(0, diagnostics.size)
    }

    @Test
    fun `should not flag empty braces in string literals`(): Unit = runBlocking {
        val code = """
            class Example {
                String doubleQuoted = "{}"
                String singleQuoted = '{}'
                String spaced = "{ }"
                String tripleQuoted = '''{}'''
            }
        """.trimIndent()

        val context = mockContext()
        val diagnostics = rule.analyze(URI.create("file:///test.groovy"), code, context)

        assertEquals(0, diagnostics.size)
    }

    @Test
    fun `should not flag empty braces in Spock feature method names`(): Unit = runBlocking {
        val code = """
            class ExampleSpec {
                def "parses {} payload cleanly"() {
                    expect:
                    true
                }
            }
        """.trimIndent()

        val context = mockContext()
        val diagnostics = rule.analyze(URI.create("file:///test.groovy"), code, context)

        assertEquals(0, diagnostics.size)
    }

    @Test
    fun `should still flag real empty block after string literal on the same line`(): Unit = runBlocking {
        val code = """def json = "{}"; void empty() {}"""

        val context = mockContext()
        val diagnostics = rule.analyze(URI.create("file:///test.groovy"), code, context)

        assertEquals(1, diagnostics.size)
        val range = diagnostics.single().range
        assertEquals(0, range.start.line)
        assertEquals(code.lastIndexOf("{}"), range.start.character)
        assertEquals(code.length, range.end.character)
    }

    private fun mockContext(): RuleContext {
        val context = mockk<RuleContext>()
        every { context.hasErrors() } returns false
        every { context.getAst() } returns null
        return context
    }
}
