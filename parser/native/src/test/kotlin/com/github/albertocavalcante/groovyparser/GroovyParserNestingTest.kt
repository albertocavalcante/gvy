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
import java.util.concurrent.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    private fun assertDegradedToDiagnostic(
        result: ParseResult,
        line: Int? = null,
        column: Int? = null,
        fallback: Fallback = Fallback.TOO_DEEPLY_NESTED,
    ) {
        assertNull(result.ast)
        assertEquals(fallback, result.outcome.fallback)
        assertTrue(result.outcome.typesUnresolved)
        val diagnostic = result.diagnostics.single()
        assertEquals(ParserSeverity.ERROR, diagnostic.severity)
        assertEquals(TOO_DEEPLY_NESTED_CODE, diagnostic.code)
        assertTrue(diagnostic.message.contains("analysis skipped"), diagnostic.message)
        assertEquals(1, result.diagnostics.size)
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
        var compiles = 0
        val counting = GroovyParserFacade(ClassLoader.getPlatformClassLoader(), ::SdkFallbackGroovyClassLoader) {
            compiles++
        }
        assertFast("braces") {
            val result = counting.parse(request("x { ".repeat(5_000) + "}".repeat(5_000)))
            assertDegradedToDiagnostic(result, line = 0, column = (tooDeep - 1) * 4 + 2)
            assertEquals(
                "Braces, brackets, parentheses and \${} nest deeper than $limit here; " +
                    "analysis skipped to stay responsive",
                result.diagnostics.single().message,
            )
        }
        assertEquals(0, compiles, "the compile must not start")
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
    fun `mid-typing Jenkins text gets a normal result and not an exception`() {
        val inputs = listOf(
            "node {\n    echo \"Build #\${current\n}\n",
            "pipeline {\n  agent any\n  stages {\n    stage('x') {\n      steps {\n        sh \"echo \${env.\n",
            "node {\n  def s = '\n}\n",
            "node {\n  sh \"\"\"abc\n",
            "node {\n  def r = /unterminated\n}\n",
            "node { def a = \\",
        )

        for (input in inputs) {
            val result = parser.parse(request(input, phase = Phases.CONVERSION))

            assertNull(result.outcome.fallback, "input: $input")
            assertTrue(!result.isSuccessful, "the compiler reports its own syntax error for: $input")
        }
    }

    @Test
    fun `a limit in the request is honoured`() {
        val result = parser.parse(request("a { b { c { } } }").let { it.copy(maxNesting = 2) })

        assertDegradedToDiagnostic(result)
        assertTrue(result.diagnostics.single().message.contains("deeper than 2 here"))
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
            assertTrue(result.outcome.excludedSources.single().tooDeeplyNested)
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

        assertNull(result.ast)
        assertEquals(Fallback.STACK_OVERFLOW, result.outcome.fallback)
        assertEquals(2, calls, "an overflow must not trigger a retry of the same text")
        // One ERROR at 0:0, so every consumer that reads success from the diagnostics sees a failure.
        assertTrue(!result.isSuccessful)
        val error = result.diagnostics.single()
        assertEquals(ParserSeverity.ERROR, error.severity)
        assertEquals(0, error.range.start.line)
        assertEquals(0, error.range.start.character)
        assertEquals("Nesting is too deep for the compiler; analysis skipped for this file", error.message)
    }

    @Test
    fun `an overflow of the file compiled alone counts the other files that were left out`() {
        val otherUri = URI.create("file:///w/Other.groovy")
        var calls = 0

        val result = parser.parse(
            request("class Fine {}", phase = Phases.CONVERSION, openSources = mapOf(otherUri to "class Other {}")) {
                // the first compile overflows (call 2), and so does the compile of the file alone (call 4)
                if (++calls == 2 || calls == 4) throw StackOverflowError()
            },
        )

        assertEquals(Fallback.STACK_OVERFLOW, result.outcome.fallback)
        assertEquals(
            "Nesting is too deep for the compiler; analysis skipped for this file " +
                "(1 other file was left out while it was compiled alone)",
            result.diagnostics.single().message,
        )
        assertTrue(!result.isSuccessful)
    }

    @Test
    fun `a compile on a small stack never throws an Error at the caller`() {
        // Not coverage of the StackOverflowError catch: on a stack this size Groovy absorbs the overflow itself and
        // reports "parsing failed". The synthetic overflow test above covers the catch.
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

    @Test
    fun `a deep buffer's disk copy is not re-added by the class locator`() {
        val onDisk = tempDir.resolve("Other.groovy").also { it.toFile().writeText("class Other {}") }

        val result = parser.parse(
            ParseRequest(
                uri = uri,
                content = "class Deep { Other other }",
                openSources = mapOf(onDisk.toUri() to "x { ".repeat(500) + "}".repeat(500)),
                workspaceClassLocator = { name -> if (name.endsWith("Other")) listOf(onDisk) else emptyList() },
                compilePhase = Phases.CANONICALIZATION,
            ),
        )

        val names = result.compilationUnit.ast.modules.mapNotNull { it.context?.name }
        assertTrue(names.none { it.contains(tempDir.toString()) }, "the unit compiled the excluded file: $names")
        assertEquals(listOf(onDisk.toUri().toString()), result.outcome.excludedSources.map { it.source })
    }

    @Test
    fun `an overflow caused by another open buffer does not blame the primary file`() {
        val otherUri = URI.create("file:///w/Other.groovy")
        val other = "class Other { def x = a" + ".b()".repeat(6_000) + " }"

        val result = parser.parse(request("class Fine { String s = 'ok' }", openSources = mapOf(otherUri to other)))

        assertNotNull(result.ast)
        assertNull(result.outcome.fallback)
        assertTrue(result.isSuccessful, result.diagnostics.toString())
        assertEquals(listOf(otherUri.toString()), result.outcome.excludedSources.map { it.source })
        val left = result.outcome.excludedSources.single()
        assertTrue(left.isolatedAfterOverflow)
        assertTrue(!left.tooDeeplyNested, "a bystander is not labelled as too deep")
    }

    @Test
    fun `verdicts are keyed by a digest and keep no text`() {
        val marker = "RETAINED_MARKER_" + System.nanoTime()
        val text = "class Fine { String s = '$marker' }"
        NestingBound.exceededAt(text, limit) {}
        val before = NestingBound.scans

        NestingBound.exceededAt(String(text.toCharArray()), limit) {}

        assertEquals(before, NestingBound.scans, "an equal text in another String instance hits the cache")
        assertTrue(NestingBound.rememberedKeys().none { it.contains(marker) }, "the cache must not retain text")
    }

    @Test
    fun `the open buffers of a compile are lexed once, not on every compile`() {
        val otherUri = URI.create("file:///w/Other.groovy")
        val other = "class Other { /* unique " + System.nanoTime() + " */ }"
        val before = NestingBound.scans

        val primary = "class Fine${System.nanoTime()} {}"
        repeat(3) { parser.parse(request(primary, openSources = mapOf(otherUri to other))) }

        // the primary text is the same too: two texts, lexed once each
        assertEquals(2, NestingBound.scans - before)
    }

    @Test
    fun `a cancellation during the nesting scan propagates`() {
        var calls = 0
        assertFailsWith<CancellationException> {
            parser.parse(
                request("a;".repeat(10_000) + System.nanoTime()) {
                    if (++calls == 1) throw CancellationException("cancelled")
                },
            )
        }
    }

    @Test
    fun `a cancelled caller of a deeply nested source gets the cancellation, not the fallback`() {
        val content = "x { ".repeat(tooDeep) + "}".repeat(tooDeep)
        val cancelled = request(content) { throw CancellationException("cancelled") }

        // Twice: the second time the verdict is cached and nothing is scanned.
        repeat(2) { assertFailsWith<CancellationException> { parser.parse(cancelled) } }
    }

    @Test
    fun `the scan reads the open buffer the compile reads, not an older locator buffer`() {
        val onDisk = tempDir.resolve("Other.groovy").also { it.toFile().writeText("class Other {}") }
        val deep = "class Other {}\n" + "x { ".repeat(500) + "}".repeat(500)

        val result = parser.parseWithSourceFilter(
            request("class Deep { Other other }", openSources = mapOf(onDisk.toUri() to deep)),
            sourceFilter = null,
            locatorBuffers = mapOf(onDisk.toUri() to "class Other {}"),
        )

        val left = result.outcome.excludedSources.single()
        assertEquals(onDisk.toUri().toString(), left.source)
        // A recompile after a failed compile also lists the file; only the scan says it was too deep.
        assertTrue(left.tooDeeplyNested, left.reason)
    }

    @Test
    fun `the compile of a file alone hides the disk copies of the files left out`() {
        val open = tempDir.resolve("Open.groovy")
        val buffered = tempDir.resolve("Buffered.groovy")
        val workspace = tempDir.resolve("Workspace.groovy")
        val request = request("class Fine {}", openSources = mapOf(open.toUri() to "class Open {}"))
            .copy(workspaceSources = listOf(workspace))

        val (alone, _) = withoutOtherSources(request, mapOf(buffered.toUri() to "class Buffered {}"))

        assertEquals(setOf(open, buffered, workspace), alone.excludedSources)
    }

    @Test
    fun `an overflow from a dropped open file on a source root still leaves this file its AST`() {
        val other = "class Other { def x = a" + ".b()".repeat(6_000) + " }"
        val onDisk = tempDir.resolve("Other.groovy").also { it.toFile().writeText(other) }

        val result = parser.parse(
            request("class Fine { Other value }", openSources = mapOf(onDisk.toUri() to other))
                .copy(sourceRoots = listOf(tempDir)),
        )

        assertNotNull(result.ast)
        assertNull(result.outcome.fallback)
        assertTrue(result.outcome.excludedSources.single().isolatedAfterOverflow)
    }

    @Test
    fun `an overflow from a source root file is not blamed on the file that names it`() {
        val other = "class Other { def x = a" + ".b()".repeat(6_000) + " }"
        tempDir.resolve("Other.groovy").toFile().writeText(other)

        val result = parser.parse(request("class Fine { Other value }").copy(sourceRoots = listOf(tempDir)))

        assertNotNull(result.ast)
        assertNull(result.outcome.fallback)
        assertEquals(listOf("Other"), result.outcome.stubbedClasses)
    }

    @Test
    fun `the diagnostic column counts UTF-16 units`() {
        val prefix = "s = \"😀😀\"; "
        val result = parser.parse(request(prefix + "x { ".repeat(limit + 1) + "}".repeat(limit + 1)))

        assertDegradedToDiagnostic(result, line = 0, column = prefix.length + limit * 4 + 2)
    }

    private companion object {
        const val TINY_STACK_BYTES = 256L * 1024
    }
}
