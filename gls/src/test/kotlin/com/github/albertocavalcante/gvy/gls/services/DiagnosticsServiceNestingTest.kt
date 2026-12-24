// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.compilation.CompilationResult
import com.github.albertocavalcante.gvy.gls.compilation.CompilationResultMapper
import com.github.albertocavalcante.gvy.gls.providers.diagnostics.StreamingDiagnosticProvider
import com.github.albertocavalcante.nativeapi.Fallback
import com.github.albertocavalcante.nativeapi.ParseOutcome
import com.github.albertocavalcante.nativeapi.ParseRequest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.control.Phases
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A document the parser refused for its nesting is not compiled again by a diagnostic provider (#3152). */
class DiagnosticsServiceNestingTest {
    private val uri = URI.create("file:///w/Deep.groovy")

    private class CountingProvider(override val id: String, override val compilesSource: Boolean) :
        StreamingDiagnosticProvider {
        val runs = AtomicInteger()
        override suspend fun provideDiagnostics(uri: URI, content: String): Flow<Diagnostic> {
            runs.incrementAndGet()
            return flowOf(Diagnostic(Range(Position(0, 0), Position(0, 1)), "from $id"))
        }
    }

    private fun compile(content: String): CompilationResult {
        val parsed = GroovyParserFacade().parse(
            ParseRequest(uri = uri, content = content, compilePhase = Phases.CANONICALIZATION),
        )
        return CompilationResultMapper().map(parsed, content)
    }

    @Test
    fun `providers that compile the source are skipped for a deeply nested document`(): Unit = runBlocking {
        val deep = "x { ".repeat(1_000) + "}".repeat(1_000)
        val compiling = CountingProvider("codenarc", compilesSource = true)
        val reading = CountingProvider("parser", compilesSource = false)

        val result = DiagnosticsService(listOf(compiling, reading)).collectDiagnostics(uri, deep, compile(deep))

        assertEquals(0, compiling.runs.get(), "a provider that compiles the source must not run on it")
        assertEquals(1, reading.runs.get())
        assertEquals(listOf("from parser"), result.diagnostics.map { it.message })
        assertEquals(listOf("codenarc", "parser"), result.providerIds, "a skipped provider still owns its diagnostics")
    }

    @Test
    fun `every provider runs for an ordinary document`(): Unit = runBlocking {
        val source = "class A {}"
        val compiling = CountingProvider("codenarc", compilesSource = true)

        DiagnosticsService(listOf(compiling)).collectDiagnostics(uri, source, compile(source))

        assertTrue(compiling.runs.get() == 1)
    }

    @Test
    fun `providers that compile the source are skipped after a compiler stack overflow too`(): Unit = runBlocking {
        val source = "class A {}"
        val compiling = CountingProvider("codenarc", compilesSource = true)
        val overflowed = compile(source).copy(
            outcome = ParseOutcome(requestedPhase = Phases.CANONICALIZATION, fallback = Fallback.STACK_OVERFLOW),
        )

        DiagnosticsService(listOf(compiling)).collectDiagnostics(uri, source, overflowed)

        assertEquals(0, compiling.runs.get())
    }
}
