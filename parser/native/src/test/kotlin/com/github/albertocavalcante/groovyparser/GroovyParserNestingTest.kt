// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.nativeapi.DEFAULT_MAX_NESTING
import com.github.albertocavalcante.nativeapi.Fallback
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import com.github.albertocavalcante.nativeapi.ParserSeverity
import com.github.albertocavalcante.nativeapi.TOO_DEEPLY_NESTED_CODE
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A source nested past [ParseRequest.maxNesting] is not compiled: the Groovy parser needs minutes of CPU for
 * thousands of nested closures and overflows its stack on deeper input, and nothing can cancel it mid-parse (#3152).
 *
 * Measured with `GroovyParserFacade.parse` on a default JVM thread (Apple silicon, JDK 21, no limit), on
 * `"x { ".repeat(n) + "}".repeat(n)`:
 *
 * | n    | CONVERSION          | CANONICALIZATION    |
 * | ---- | ------------------- | ------------------- |
 * | 100  | 133 ms              | 49 ms               |
 * | 250  | 205 ms              | 68 ms               |
 * | 500  | 268 ms, no AST      | 111 ms, compile fails |
 * | 1000 | no result in 120 s  | not reached         |
 *
 * `{ -> ` closures also fail from 500 and nested parentheses stay cheap. [DEFAULT_MAX_NESTING] is 100: above any
 * hand-written code and where the compile still takes well under a second.
 */
class GroovyParserNestingTest {
    private val parser = GroovyParserFacade()
    private val uri = URI.create("file:///w/Deep.groovy")
    private val limit = DEFAULT_MAX_NESTING
    private val tooDeep = limit + 1

    @TempDir
    lateinit var tempDir: Path

    private fun request(
        content: String,
        phase: Int = Phases.CANONICALIZATION,
        openSources: Map<URI, String> = emptyMap(),
        hook: () -> Unit = {},
    ) = ParseRequest(
        uri = uri,
        content = content,
        compilePhase = phase,
        openSources = openSources,
        checkCancelled = hook,
    )

    private fun assertDegradedToDiagnostic(result: ParseResult, line: Int? = null, column: Int? = null) {
        assertNull(result.ast)
        assertEquals(Fallback.TOO_DEEPLY_NESTED, result.outcome.fallback)
        assertTrue(result.outcome.typesUnresolved)
        val diagnostic = result.diagnostics.single()
        assertEquals(ParserSeverity.ERROR, diagnostic.severity)
        assertEquals(TOO_DEEPLY_NESTED_CODE, diagnostic.code)
        assertTrue(diagnostic.message.contains("analysis skipped"), diagnostic.message)
        if (line != null) assertEquals(line, diagnostic.range.start.line)
        if (column != null) assertEquals(column, diagnostic.range.start.character)
    }

    private fun assertFast(label: String, block: () -> Unit) {
        val started = System.nanoTime()
        block()
        val millis = (System.nanoTime() - started) / 1_000_000
        assertTrue(millis < 5_000, "$label took $millis ms")
    }

    @Test
    fun `deep braces are not compiled`() {
        var compiled = false
        assertFast("braces") {
            val result = parser.parse(request("x { ".repeat(5_000) + "}".repeat(5_000)) { compiled = true })
            assertDegradedToDiagnostic(result, line = 0, column = (tooDeep - 1) * 4 + 2)
        }
        assertEquals(false, compiled, "the compile must not start")
    }

    @Test
    fun `deep parentheses are not compiled`() {
        assertFast("parens") {
            assertDegradedToDiagnostic(parser.parse(request("x = " + "(".repeat(2_000) + "1" + ")".repeat(2_000))))
        }
    }

    @Test
    fun `deep GString interpolation is not compiled`() {
        assertFast("gstring") {
            assertDegradedToDiagnostic(
                parser.parse(request("x = \"\${" + "(".repeat(1_000) + ")".repeat(1_000) + "}\"")),
            )
        }
    }

    @Test
    fun `deep nesting after a slashy string with a quote is still found`() {
        assertFast("slashy") {
            assertDegradedToDiagnostic(
                parser.parse(request("x = /'/; [" + "[".repeat(1_000) + "]".repeat(1_000) + "]")),
            )
        }
    }

    @Test
    fun `the diagnostic points at the opener that first passed the limit`() {
        val source = "a {\n" + "  b {\n".repeat(limit) + "}\n".repeat(limit + 1)

        val result = parser.parse(request(source, phase = Phases.CONVERSION))

        assertDegradedToDiagnostic(result, line = limit, column = 4)
    }

    @Test
    fun `nesting at the limit still compiles`() {
        val result = parser.parse(request("x { ".repeat(limit) + "}".repeat(limit)))

        assertNotNull(result.ast)
        assertNull(result.outcome.fallback)
    }

    @Test
    fun `a limit in the request is honoured`() {
        val result = parser.parse(request("a { b { c { } } }").let { it.copy(maxNesting = 2) })

        assertDegradedToDiagnostic(result)
        assertTrue(result.diagnostics.single().message.contains("2 levels"))
    }

    @Test
    fun `a deep other open buffer is left out and the primary file still compiles`() {
        val deepUri = URI.create("file:///w/Other.groovy")
        val deepSource = "class Other {}\n" + "x { ".repeat(5_000) + "}".repeat(5_000)

        assertFast("other open source") {
            val result = parser.parse(
                request("class Deep { String s = 'ok' }", openSources = mapOf(deepUri to deepSource)),
            )

            assertNotNull(result.ast)
            assertTrue(result.isSuccessful, result.diagnostics.toString())
            assertEquals(listOf(deepUri.toString()), result.outcome.excludedSources.map { it.source })
            assertTrue(result.outcome.excludedSources.single().reason.contains("nested deeper"))
            assertNull(result.outcome.fallback)
        }
    }

    @Test
    fun `a deep open buffer also takes its disk copy out of the compile`() {
        val onDisk = tempDir.resolve("Other.groovy").also { it.toFile().writeText("class Other {}") }

        val result = parser.parse(
            ParseRequest(
                uri = uri,
                content = "class Deep {}",
                workspaceSources = listOf(onDisk),
                openSources = mapOf(onDisk.toUri() to "x { ".repeat(500) + "}".repeat(500)),
                compilePhase = Phases.CANONICALIZATION,
            ),
        )

        assertNotNull(result.ast)
        assertEquals(listOf(onDisk.toUri().toString()), result.outcome.excludedSources.map { it.source })
    }

    @Test
    fun `a stack overflow in the compiler becomes the same degraded result`() {
        var calls = 0
        val result = parser.parse(
            request("class Fine {}", phase = Phases.CONVERSION) {
                if (++calls == 2) throw StackOverflowError()
            },
        )

        assertDegradedToDiagnostic(result)
        assertEquals(2, calls, "an overflow must not trigger a retry of the same text")
        assertTrue(result.diagnostics.single().message.contains("too deeply"), result.diagnostics.toString())
    }

    @Test
    fun `a stack overflow on a thread with a tiny stack does not escape the parse`() {
        var outcome: Result<ParseResult>? = null
        val thread = Thread(null, {
            outcome = runCatching {
                parser.parse(request("x { ".repeat(limit) + "}".repeat(limit), phase = Phases.CONVERSION))
            }
        }, "tiny-stack", TINY_STACK_BYTES)
        thread.start()
        thread.join()

        val result = assertNotNull(outcome).getOrThrow()
        // Either the stack was enough or the failure was reported as a diagnostic; never an escaped Error.
        assertTrue(result.ast != null || !result.isSuccessful, "$result")
    }

    private companion object {
        const val TINY_STACK_BYTES = 256L * 1024
    }
}
