// SPDX-FileCopyrightText: Alberto Cavalante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.compilation.CompiledDocumentSnapshot
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.providers.semantictokens.SemanticTokensHandler
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import com.github.albertocavalcante.gvy.source.DocumentVersion
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import groovy.lang.GroovyClassLoader
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import org.codehaus.groovy.control.Phases
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TransientParseOwnershipTest {
    private val uri = URI.create("file:///TransientOwner.groovy")
    private val documents = DocumentProvider()
    private val actual = GroovyCompilationService(documentProvider = documents)
    private val compilation = spyk(actual)
    private val parser = GroovyParserFacade()
    private val loaders = mutableListOf<GroovyClassLoader>()
    private val realLoaders = mutableListOf<GroovyClassLoader>()
    private val signatureHelp = SignatureHelpProvider(
        compilation,
        documents,
        SemanticTypeResolver(compilation.classpathService.getTypeSolver()),
    )

    @AfterEach
    fun close() {
        realLoaders.forEach { it.close() }
        actual.shutdown()
    }

    /** Substitute a tracked loader while retaining the real one for test teardown. */
    private fun trackedParse(source: String): ParseResult {
        val parsed = parser.parse(ParseRequest(uri, source, compilePhase = Phases.CANONICALIZATION))
        realLoaders += parsed.compilationUnit.classLoader
        val loader = mockk<GroovyClassLoader>(relaxed = true)
        val unit = spyk(parsed.compilationUnit)
        every { unit.classLoader } returns loader
        loaders += loader
        return parsed.copy(compilationUnit = unit)
    }

    private fun assertClosed() = loaders.forEach { loader -> verify(exactly = 1) { loader.close() } }

    @Test
    fun `semantic tokens close their transient loader after use`(): Unit = runTest {
        val source = "class Fresh {}\n"
        documents.put(uri, source, DocumentVersion.of(1))
        val parsed = trackedParse(source)
        coEvery { compilation.compileTransient(uri, source, Phases.CANONICALIZATION) } returns parsed
        val tokens = SemanticTokensHandler(compilation, documents).getSemanticTokens(uri)
        assertTrue(tokens.data.isNotEmpty())
        assertClosed()
    }

    @Test
    fun `cached parses remain borrowed by tokens and signature help`(): Unit = runTest {
        val source = "class Fresh { void go() { println(1) } }\n"
        documents.put(uri, source, DocumentVersion.of(1))
        val parsed = trackedParse(source)
        every { compilation.getCompiledSnapshot(uri) } returns CompiledDocumentSnapshot(source, parsed)
        assertTrue(SemanticTokensHandler(compilation, documents).getSemanticTokens(uri).data.isNotEmpty())
        signatureHelp.provideSignatureHelp(uri.toString(), Position(0, source.indexOf("println(") + 8))
        verify(exactly = 0) { loaders.single().close() }
    }

    @Test
    fun `stale semantic token input closes its transient loader`(): Unit = runTest {
        val source = "class Fresh {}\n"
        documents.put(uri, source, DocumentVersion.of(1))
        val parsed = trackedParse(source)
        coEvery { compilation.compileTransient(uri, source, Phases.CANONICALIZATION) } coAnswers {
            documents.put(uri, "class Changed {}", DocumentVersion.of(2))
            parsed
        }
        assertFailsWith<ResponseErrorException> { SemanticTokensHandler(compilation, documents).getSemanticTokens(uri) }
        assertClosed()
    }

    @Test
    fun `cancelled semantic tokens close a delivered transient loader`(): Unit = runTest {
        val source = "class Fresh {}\n"
        documents.put(uri, source, DocumentVersion.of(1))
        val parsed = trackedParse(source)
        coEvery { compilation.compileTransient(uri, source, Phases.CANONICALIZATION) } coAnswers {
            currentCoroutineContext().cancel()
            parsed
        }
        val request = async { SemanticTokensHandler(compilation, documents).getSemanticTokens(uri) }
        assertFailsWith<CancellationException> { request.await() }
        assertClosed()
    }

    @Test
    fun `stale repaired signature help closes both transient loaders`(): Unit = runTest {
        val source = "class Example { def run() { println("
        documents.put(uri, source, DocumentVersion.of(1))
        coEvery { compilation.compileTransient(uri, any(), any()) } coAnswers {
            val parsed = trackedParse(secondArg())
            if (loaders.size == 2) documents.put(uri, "class Changed {}", DocumentVersion.of(2))
            parsed
        }
        assertFailsWith<ResponseErrorException> {
            signatureHelp.provideSignatureHelp(uri.toString(), Position(0, source.length))
        }
        assertEquals(2, loaders.size)
        assertClosed()
    }

    @Test
    fun `signature help closes current and repaired transient parses after rendering`(): Unit = runTest {
        val source = "class Example { def run() { println("
        documents.put(uri, source, DocumentVersion.of(1))
        coEvery { compilation.compileTransient(uri, any(), any()) } coAnswers { trackedParse(secondArg()) }
        val result = signatureHelp.provideSignatureHelp(uri.toString(), Position(0, source.length))
        assertTrue(result.signatures.any { it.label.startsWith("void println") })
        assertEquals(2, loaders.size, "the test must exercise exactly one repaired parse")
        assertClosed()
    }
}
