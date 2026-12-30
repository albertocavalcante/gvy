// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.diagnostics

import com.github.albertocavalcante.gvy.gls.compilation.CompilationResult
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.compilation.SymbolIndexingService
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.services.DiagnosticsCollectionResult
import com.github.albertocavalcante.gvy.gls.services.DiagnosticsService
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.services.GroovyTextDocumentService
import com.github.albertocavalcante.gvy.gls.services.GroovyTextDocumentServiceOptions
import com.github.albertocavalcante.gvy.source.DocumentVersion
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.services.LanguageClient
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DiagnosticsOrchestratorSnapshotTest {
    private val uri = URI.create("file:///workspace/Example.groovy")
    private val content = "class Example {}"

    private class Fixture(
        scope: CoroutineScope,
        val uri: URI,
        content: String,
        version: Int = 7,
    ) {
        val documents = DocumentProvider().apply { put(uri, content, DocumentVersion.of(version)) }
        val compilation = mockk<GroovyCompilationService>()
        val diagnostics = mockk<DiagnosticsService>()
        val publications = mutableListOf<PublishDiagnosticsParams>()
        val client = mockk<LanguageClient>()
        var beforeClientLookup: (Int) -> Unit = {}
        private val lookups = AtomicInteger()
        val orchestrator: DiagnosticsOrchestrator

        init {
            val result = mockk<CompilationResult>()
            every { result.diagnostics } returns listOf(diagnostic("parser"))
            every { result.parseCompleted } returns true
            every { result.outcome } returns null
            every { result.sourceMembershipKnown } returns null
            every { result.sourceVisibilityKnown } returns null
            coEvery { compilation.compileAsync(any(), uri, any()) } returns CompletableDeferred(result)
            coEvery { diagnostics.collectDiagnostics(uri, any(), any()) } returns
                DiagnosticsCollectionResult(listOf(diagnostic("provider")), emptyList(), emptyList())
            every { client.publishDiagnostics(capture(publications)) } just Runs
            orchestrator = DiagnosticsOrchestrator(
                scope,
                compilation,
                diagnostics,
                documents,
                ServerConfiguration(),
                {
                    beforeClientLookup(lookups.incrementAndGet())
                    client
                },
            )
        }

        companion object {
            fun diagnostic(message: String) = Diagnostic().apply { this.message = message }
        }
    }

    private class ServiceFixture(scope: CoroutineScope, uri: URI) {
        val documents = DocumentProvider()
        val compilation = mockk<GroovyCompilationService>(relaxed = true)
        val indexing = mockk<SymbolIndexingService>(relaxed = true)
        val client = mockk<LanguageClient>()
        val publications = mutableListOf<PublishDiagnosticsParams>()
        var beforeClientLookup: () -> Unit = {}
        val service: GroovyTextDocumentService

        init {
            every { compilation.symbolIndexingService } returns indexing
            // A relaxed mock would answer a mocked URI: the document is listed as opened, so it shadows nothing.
            every { compilation.onShadowingDocumentClosed(any()) } returns null
            var generation = 0
            coEvery { compilation.compileAsync(any(), uri, any()) } answers {
                CompletableDeferred(
                    CompilationResult(
                        isSuccess = true,
                        ast = null,
                        diagnostics = listOf(Fixture.diagnostic("parse ${++generation}")),
                        sourceText = thirdArg(),
                        parseCompleted = true,
                    ),
                )
            }
            every { client.publishDiagnostics(capture(publications)) } just Runs
            val base = ServerConfiguration()
            service = GroovyTextDocumentService(
                scope,
                compilation,
                GroovyTextDocumentServiceOptions(
                    documentProvider = documents,
                    serverConfiguration = base.copy(
                        diagnosticConfig = base.diagnosticConfig.copy(
                            disabledProviders = setOf("codenarc", "custom-rules", "unused-imports"),
                        ),
                    ),
                    client = {
                        beforeClientLookup()
                        client
                    },
                ),
            )
        }
    }

    @Test
    fun `parser and merged publications carry their captured document version`(): Unit = runTest {
        val fixture = Fixture(this, uri, content)

        fixture.orchestrator.trigger(uri, content)
        advanceUntilIdle()

        assertEquals(listOf(7, 7), fixture.publications.map { it.version })
        assertEquals(listOf("parser"), fixture.publications.first().diagnostics.map { it.message })
        assertEquals(listOf("parser", "provider"), fixture.publications.last().diagnostics.map { it.message })
    }

    @Test
    fun `parser publication rejects an edit accepted during client lookup`(): Unit = runTest {
        val fixture = Fixture(this, uri, content)
        fixture.beforeClientLookup = { lookup ->
            if (lookup == 1) fixture.documents.update(uri, "class Changed {}", DocumentVersion.of(8))
        }

        fixture.orchestrator.trigger(uri, content)
        advanceUntilIdle()

        assertTrue(fixture.publications.isEmpty(), "An accepted edit retires the old parser and provider results")
    }

    @Test
    fun `merged publication rejects an edit accepted after parser publication`(): Unit = runTest {
        val fixture = Fixture(this, uri, content)
        fixture.beforeClientLookup = { lookup ->
            if (lookup == 2) fixture.documents.update(uri, "class Changed {}", DocumentVersion.of(8))
        }

        fixture.orchestrator.trigger(uri, content)
        advanceUntilIdle()

        assertEquals(1, fixture.publications.size)
        assertEquals(listOf("parser"), fixture.publications.single().diagnostics.map { it.message })
    }

    @Test
    fun `publication rejects a closed document even after its cancellation check`(): Unit = runTest {
        val fixture = Fixture(this, uri, content)
        fixture.beforeClientLookup = { lookup -> if (lookup == 1) fixture.documents.remove(uri) }

        fixture.orchestrator.trigger(uri, content)
        advanceUntilIdle()

        assertTrue(fixture.publications.isEmpty())
    }

    @Test
    fun `same text and version on reopen cannot inherit the retired publication`(): Unit = runTest {
        val fixture = Fixture(this, uri, content)
        fixture.beforeClientLookup = { lookup ->
            if (lookup == 1) {
                fixture.documents.remove(uri)
                fixture.documents.put(uri, content, DocumentVersion.of(7))
            }
        }

        fixture.orchestrator.trigger(uri, content)
        advanceUntilIdle()

        assertTrue(fixture.publications.isEmpty(), "Equal snapshot values must not erase document incarnation")
    }

    @Test
    fun `cancellation during client lookup suppresses the pending publication`(): Unit = runTest {
        val fixture = Fixture(this, uri, content)
        fixture.beforeClientLookup = { lookup -> if (lookup == 1) fixture.orchestrator.cancelAndRemove(uri) }

        fixture.orchestrator.trigger(uri, content)
        advanceUntilIdle()

        assertTrue(fixture.publications.isEmpty())
    }

    @Test
    fun `a queued job cannot adopt a document accepted after its trigger`(): Unit = runTest {
        val fixture = Fixture(this, uri, content)

        fixture.orchestrator.trigger(uri, content)
        fixture.documents.update(uri, "class Changed {}", DocumentVersion.of(8))
        advanceUntilIdle()

        assertTrue(fixture.publications.isEmpty())
    }

    @Test
    fun `an obsolete text trigger cannot attach its result to the current version`(): Unit = runTest {
        val fixture = Fixture(this, uri, content)
        fixture.documents.update(uri, "class Changed {}", DocumentVersion.of(8))

        fixture.orchestrator.trigger(uri, content)
        advanceUntilIdle()

        assertTrue(fixture.publications.isEmpty())
        coVerify(exactly = 0) { fixture.compilation.compileAsync(any(), any(), any()) }
    }

    @Test
    fun `configuration replacement during client lookup retires the old publication`(): Unit = runTest {
        val fixture = Fixture(this, uri, content)
        fixture.beforeClientLookup = { lookup ->
            if (lookup == 1) {
                fixture.orchestrator.updateConfiguration(
                    ServerConfiguration(maxNumberOfProblems = 0),
                    fixture.diagnostics,
                )
            }
        }

        fixture.orchestrator.trigger(uri, content)
        advanceUntilIdle()

        assertTrue(fixture.publications.isNotEmpty(), "Current configuration must still publish")
        assertTrue(fixture.publications.all { it.diagnostics.isEmpty() })
    }

    @Test
    fun `text document close clears diagnostics without a trailing retired publication`(): Unit = runTest {
        val fixture = ServiceFixture(this, uri)
        var closeOnLookup = true
        fixture.beforeClientLookup = {
            if (closeOnLookup) {
                closeOnLookup = false
                fixture.service.didClose(DidCloseTextDocumentParams(TextDocumentIdentifier(uri.toString())))
            }
        }

        fixture.service.didOpen(open())
        advanceUntilIdle()

        assertNull(fixture.documents.getSnapshot(uri))
        assertEquals(1, fixture.publications.size)
        assertTrue(fixture.publications.single().diagnostics.isEmpty())
    }

    @Test
    fun `an accepted version only change publishes diagnostics for that version`(): Unit = runTest {
        val fixture = ServiceFixture(this, uri)

        fixture.service.didOpen(open())
        fixture.service.didChange(
            DidChangeTextDocumentParams(VersionedTextDocumentIdentifier(uri.toString(), 2), emptyList()),
        )
        advanceUntilIdle()

        val result = fixture.service.awaitCurrentDiagnostics(uri, 2)
        assertTrue(result.failures.isEmpty(), "The terminal analysis must succeed: ${result.failures}")
        assertEquals(2, result.version)
        assertEquals(listOf("parse 1"), result.diagnostics.map { it.message })
        assertEquals(listOf(2), fixture.publications.map { it.version })
        assertEquals(listOf("parse 1"), fixture.publications.single().diagnostics.map { it.message })
    }

    @Test
    fun `a reopen during close client lookup cannot be cleared by the retired close`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val fixture = ServiceFixture(scope, uri)
            fixture.service.didOpen(open())
            // Provider collection resumes the first run on an IO thread, where it resolves the client again before
            // completing. Let that run finish so the hook below can only intercept close's own client lookup.
            val first = runBlocking { fixture.service.awaitCurrentDiagnostics(uri, 1) }
            assertEquals(listOf("parse 1"), first.diagnostics.map { it.message })
            val reopenOnLookup = AtomicBoolean(true)
            val reopenThread = AtomicReference<Thread>()
            fixture.beforeClientLookup = {
                if (reopenOnLookup.compareAndSet(true, false)) {
                    reopenThread.set(Thread.currentThread())
                    fixture.service.didOpen(open())
                }
            }

            fixture.service.didClose(DidCloseTextDocumentParams(TextDocumentIdentifier(uri.toString())))

            assertEquals(Thread.currentThread(), reopenThread.get(), "Reopen must run in close's client lookup")
            val result = runBlocking { fixture.service.awaitCurrentDiagnostics(uri, 1) }
            assertTrue(result.failures.isEmpty(), "The reopened analysis must succeed: ${result.failures}")
            assertEquals(listOf("parse 2"), result.diagnostics.map { it.message })
            assertEquals(content, fixture.documents.get(uri))
            assertEquals("parse 2", fixture.publications.last().diagnostics.singleOrNull()?.message)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `an edit during close client lookup still closes the same incarnation`(): Unit = runTest {
        val fixture = ServiceFixture(this, uri)
        fixture.service.didOpen(open())
        var editOnLookup = true
        fixture.beforeClientLookup = {
            if (editOnLookup) {
                editOnLookup = false
                fixture.documents.update(uri, "class Edited {}", DocumentVersion.of(2))
            }
        }

        fixture.service.didClose(DidCloseTextDocumentParams(TextDocumentIdentifier(uri.toString())))
        advanceUntilIdle()

        assertNull(fixture.documents.getSnapshot(uri))
        assertEquals(1, fixture.publications.size)
        assertTrue(fixture.publications.single().diagnostics.isEmpty())
    }

    @Test
    fun `a failing client lookup still closes and refreshes the document from disk`(): Unit = runTest {
        val fixture = ServiceFixture(this, uri)
        fixture.service.didOpen(open())
        fixture.beforeClientLookup = { error("Client lookup failed") }

        assertFailsWith<IllegalStateException> {
            fixture.service.didClose(DidCloseTextDocumentParams(TextDocumentIdentifier(uri.toString())))
        }

        advanceUntilIdle()
        assertNull(fixture.documents.getSnapshot(uri))
        assertTrue(fixture.publications.isEmpty())
        coVerify(exactly = 1) { fixture.indexing.refreshAfterClose(uri, any()) }
        coVerify(exactly = 1) { fixture.compilation.refreshSemanticFromDisk(listOf(uri)) }
    }

    @Test
    fun `a failed close notification still refreshes both indices from disk`(): Unit = runTest {
        val fixture = ServiceFixture(this, uri)
        fixture.service.didOpen(open())
        every { fixture.client.publishDiagnostics(any()) } throws IllegalStateException("Send failed")

        assertFailsWith<IllegalStateException> {
            fixture.service.didClose(DidCloseTextDocumentParams(TextDocumentIdentifier(uri.toString())))
        }

        advanceUntilIdle()
        assertNull(fixture.documents.getSnapshot(uri))
        coVerify(exactly = 1) { fixture.indexing.refreshAfterClose(uri, any()) }
        coVerify(exactly = 1) { fixture.compilation.refreshSemanticFromDisk(listOf(uri)) }
    }

    @Test
    fun `a failed close notification still cancels the retired diagnostics job`(): Unit = runTest {
        val fixture = Fixture(this, uri, content)
        val compilation = CompletableDeferred<CompilationResult>()
        coEvery { fixture.compilation.compileAsync(any(), uri, any()) } returns compilation
        fixture.orchestrator.trigger(uri, content)
        runCurrent()
        val retired = assertNotNull(fixture.orchestrator.getDiagnosticJob(uri))
        every { fixture.client.publishDiagnostics(any()) } throws IllegalStateException("Send failed")

        assertFailsWith<IllegalStateException> { fixture.orchestrator.close(uri) }

        assertNull(fixture.documents.getSnapshot(uri))
        assertTrue(retired.isCancelled)
    }

    @Test
    fun `configuration and document updates do not wait for another thread resolving the client`(): Unit = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val executor = Executors.newSingleThreadExecutor()
        val resolvingClient = CountDownLatch(1)
        val releaseClient = CountDownLatch(1)
        try {
            val fixture = Fixture(scope, uri, content)
            val blockFirstLookup = AtomicBoolean(true)
            fixture.beforeClientLookup = {
                if (blockFirstLookup.compareAndSet(true, false)) {
                    resolvingClient.countDown()
                    check(releaseClient.await(10, TimeUnit.SECONDS))
                }
            }
            fixture.orchestrator.trigger(uri, content)
            assertTrue(resolvingClient.await(10, TimeUnit.SECONDS))

            val update = executor.submit {
                fixture.documents.update(uri, "class Changed {}", DocumentVersion.of(8))
                fixture.orchestrator.updateConfiguration(
                    ServerConfiguration(maxNumberOfProblems = 0),
                    fixture.diagnostics,
                )
            }
            // Client resolution is deliberately stopped. State updates must finish before it resumes.
            update.get(5, TimeUnit.SECONDS)
            releaseClient.countDown()
            fixture.orchestrator.awaitDiagnostics(uri)

            assertTrue(fixture.publications.isNotEmpty())
            assertTrue(fixture.publications.all { it.version == 8 && it.diagnostics.isEmpty() })
        } finally {
            releaseClient.countDown()
            scope.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun `didChange and cancel proceed while publishDiagnostics blocks and drop stale versions`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val executor = Executors.newSingleThreadExecutor()
        val publishStarted = CountDownLatch(1)
        val releasePublish = CountDownLatch(1)
        val recorded = CopyOnWriteArrayList<PublishDiagnosticsParams>()
        try {
            val fixture = Fixture(scope, uri, content, version = 1)
            val blockFirstPublish = AtomicBoolean(true)
            every { fixture.client.publishDiagnostics(any()) } answers {
                val params = firstArg<PublishDiagnosticsParams>()
                recorded.add(params)
                if (blockFirstPublish.compareAndSet(true, false)) {
                    publishStarted.countDown()
                    check(releasePublish.await(10, TimeUnit.SECONDS))
                }
            }

            fixture.orchestrator.trigger(uri, content)
            assertTrue(publishStarted.await(5, TimeUnit.SECONDS), "Initial publish should be in flight")

            // While v1 publishDiagnostics is blocked on IPC, didChange, cancellation, and v3 trigger must not wait.
            val editFuture = executor.submit {
                fixture.documents.update(uri, "class V2 {}", DocumentVersion.of(2))
                fixture.orchestrator.documentChanged(uri)
                fixture.orchestrator.trigger(uri, "class V2 {}")
                fixture.orchestrator.cancelAndRemove(uri)
                fixture.documents.update(uri, "class V3 {}", DocumentVersion.of(3))
                fixture.orchestrator.trigger(uri, "class V3 {}")
            }
            editFuture.get(5, TimeUnit.SECONDS)

            releasePublish.countDown()
            val latest = fixture.orchestrator.awaitCurrentDiagnostics(uri, 3)

            assertEquals(3, latest.version)
            assertTrue(recorded.none { it.version == 2 }, "Cancelled version 2 must not be published: $recorded")
            assertEquals(3, recorded.last().version, "Final publication must be version 3: $recorded")
        } finally {
            releasePublish.countDown()
            scope.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun `close clear still delivers when invalidateWorkspaceConfiguration runs before off-lock delivery`(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val executor = Executors.newSingleThreadExecutor()
            val publishStarted = CountDownLatch(1)
            val releasePublish = CountDownLatch(1)
            val recorded = CopyOnWriteArrayList<PublishDiagnosticsParams>()
            try {
                val fixture = Fixture(scope, uri, content, version = 1)
                val blockFirst = AtomicBoolean(true)
                every { fixture.client.publishDiagnostics(any()) } answers {
                    val params = firstArg<PublishDiagnosticsParams>()
                    recorded.add(params)
                    if (blockFirst.compareAndSet(true, false)) {
                        publishStarted.countDown()
                        check(releasePublish.await(10, TimeUnit.SECONDS))
                    }
                }
                fixture.orchestrator.trigger(uri, content)
                assertTrue(publishStarted.await(5, TimeUnit.SECONDS), "Initial publish should hold delivery lock")

                val closeFuture = executor.submit { fixture.orchestrator.close(uri) }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (fixture.documents.getSnapshot(uri) != null && System.nanoTime() < deadline) {
                    delay(10)
                }
                assertNull(fixture.documents.getSnapshot(uri), "close must commit state while delivery lock is held")

                fixture.orchestrator.invalidateWorkspaceConfiguration()
                releasePublish.countDown()
                closeFuture.get(5, TimeUnit.SECONDS)

                val last = recorded.last()
                assertNull(last.version, "Close clear must still be delivered after invalidateWorkspaceConfiguration")
                assertTrue(last.diagnostics.isEmpty(), "Close clear must publish empty diagnostics: $last")
            } finally {
                releasePublish.countDown()
                scope.cancel()
                executor.shutdownNow()
            }
        }

    private fun open() = DidOpenTextDocumentParams(TextDocumentItem(uri.toString(), "groovy", 1, content))
}
