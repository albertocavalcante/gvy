// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.providers.hover.HoverRequestHandler
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.control.Phases
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame

class ScriptParseReuseTest {
    private val documents = DocumentProvider()
    private val parses = AtomicInteger()
    private val service = GroovyCompilationService(
        documentProvider = documents,
        workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    parses.incrementAndGet()
                    return delegate.parse(request)
                }
            }
        },
    )
    private val uri = URI.create("file:///Pipeline.groovy")
    private val text = "def greet(String name) { name }\ngreet('world')"

    @AfterEach
    fun close(): Unit = service.shutdown()

    @Test
    fun `unchanged native hover and compilation reuse the canonical script`(): Unit = runBlocking {
        val first = compileScript()
        val params = HoverParams(TextDocumentIdentifier(uri.toString()), Position(1, 2))
        val handler = HoverRequestHandler(service, documents)
        repeat(2) {
            service.compile(uri, text)
            assertNotNull(handler.getHover(params))
        }
        assertEquals(1, parses.get())
        assertEquals(1L, service.compilationStats().parseDispatches)
        assertSame(first, service.getCompiledSnapshot(uri)?.parseResult)
    }

    @Test
    fun `validated access preserves the semantic phase but editing replaces the parse`(): Unit = runBlocking {
        val first = compileScript()
        assertSame(first, service.getValidParseResult(uri))
        assertEquals(1, parses.get())

        val edited = text.replace("world", "team")
        documents.put(uri, edited)
        service.compile(uri, edited)
        assertEquals(2, parses.get())
        assertNotSame(first, assertNotNull(service.getCompiledSnapshot(uri)).parseResult)
    }

    private suspend fun compileScript(): ParseResult {
        documents.put(uri, text)
        service.compile(uri, text)
        val parsed = assertNotNull(service.getCompiledSnapshot(uri)).parseResult
        assertEquals("Pipeline", assertNotNull(parsed.ast).classes.single().name)
        assertFalse(parsed.outcome.isDegraded)
        assertEquals(Phases.CANONICALIZATION, parsed.outcome.achievedPhase)
        return parsed
    }
}
