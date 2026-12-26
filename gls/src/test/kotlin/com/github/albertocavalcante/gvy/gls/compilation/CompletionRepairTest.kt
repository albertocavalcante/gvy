// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.services.GroovyTextDocumentService
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.gvy.source.DocumentVersion
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.control.Phases
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.Closeable
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CompletionRepairTest {
    private val uri = URI.create("file:///Completion.groovy")
    private val source = "String value = 'text'\nvalue."
    private val documents = DocumentProvider()
    private val started = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val calls = AtomicInteger()
    private val modes = java.util.concurrent.ConcurrentLinkedQueue<ParseMode>()
    private val service = GroovyCompilationService(documentProvider = documents, workerSessionDecorator = { delegate ->
        object : WorkerSession {
            override fun parse(request: ParseRequest): ParseResult {
                modes.add(request.parseMode)
                calls.incrementAndGet()
                started.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                return delegate.parse(request)
            }
        }
    })

    @AfterEach
    fun close() {
        release.countDown()
        service.shutdown()
    }

    @Test
    fun `completion repair respects single file compilation`(): Unit = runBlocking {
        val settings = ServerConfiguration(compilationMode = ServerConfiguration.CompilationMode.SINGLE_FILE)
        service.updateServerConfiguration(settings)
        service.onDocumentOpened(uri)
        documents.put(uri, source, DocumentVersion.of(1))
        release.countDown()
        val capture = assertNotNull(service.captureCompletion(uri, source))
        assertNotNull(service.compileCompletionRepair(capture, "class Repaired {}", 1, 6)).close()
        assertEquals(ParseMode.MINIMAL, modes.single())
    }

    @Test
    fun `retirement during handoff closes the undelivered loader once`(): Unit = runBlocking {
        val closed = AtomicInteger()
        val loader = Closeable { closed.incrementAndGet() }
        val delivery = PendingDelivery(uri)
        delivery.enroll()
        delivery.hold(loader)
        delivery.finishEnrollment()
        var current = true

        val result = delivery.deliverIfCurrent(current = { current }) {
            current = false
            loader
        }

        assertNull(result)
        assertEquals(1, closed.get())
    }

    @Test
    fun `cancellation during handoff closes an unclaimed loader`(): Unit = runBlocking {
        val closed = AtomicInteger()
        val loader = Closeable { closed.incrementAndGet() }
        val delivery = PendingDelivery(uri)
        delivery.enroll()
        delivery.hold(loader)
        delivery.finishEnrollment()
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            delivery.deliverIfCurrent(current = { true }) {
                currentCoroutineContext().cancel()
                loader
            }
        }

        assertFailsWith<CancellationException> { cancelled.await() }
        assertEquals(1, closed.get())
    }

    @Test
    fun `cancelled waiter leaves the delivered loader owned by its peer`(): Unit = runBlocking {
        val closed = AtomicInteger()
        val loader = Closeable { closed.incrementAndGet() }
        val delivery = PendingDelivery(uri)
        delivery.enroll()
        delivery.enroll()
        delivery.hold(loader)
        delivery.finishEnrollment()
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            delivery.deliverIfCurrent(current = { true }) {
                currentCoroutineContext().cancel()
                loader
            }
        }
        assertFailsWith<CancellationException> { cancelled.await() }
        assertEquals(0, closed.get())

        val received = delivery.deliverIfCurrent(current = { true }) { loader }
        assertSame(loader, received)
        assertEquals(0, closed.get(), "delivery transfers loader ownership to the peer")
        delivery.leave(false)
        assertEquals(1, closed.get())
    }

    private fun completionParams() = CompletionParams(TextDocumentIdentifier(uri.toString()), Position(1, 6))

    @Test
    fun `a queued completion does not attach to an identical reopened document`(): Unit = runBlocking {
        val server = GroovyTextDocumentService(this, service)
        service.onDocumentOpened(uri)
        documents.put(uri, source, DocumentVersion.of(1))
        val queued = server.completion(completionParams())
        documents.remove(uri)
        service.onDocumentOpened(uri)
        documents.put(uri, source, DocumentVersion.of(1))
        release.countDown()
        assertTrue(queued.await().left.isEmpty())
        assertEquals(0, calls.get())
    }

    @Test
    fun `two completion requests receive the same members from one held repair`(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        run {
            val server = GroovyTextDocumentService(scope, service)
            service.onDocumentOpened(uri)
            documents.put(uri, source, DocumentVersion.of(1))
            val first = server.completion(completionParams())
            assertTrue(started.await(10, TimeUnit.SECONDS))
            val second = server.completion(completionParams())
            release.countDown()
            val labels = first.await().left.map { it.label }
            assertTrue(labels.any { it.startsWith("substring") })
            assertEquals(labels, second.await().left.map { it.label })
            assertEquals(1, calls.get())
        }
    }

    @Test
    fun `editing a companion drops the cached loader but an active borrower can finish`(): Unit = runBlocking {
        val companion = URI.create("file:///Companion.groovy")
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val server = GroovyTextDocumentService(scope, service)
            service.onDocumentOpened(uri)
            documents.put(uri, source, DocumentVersion.of(1))
            service.onDocumentOpened(companion)
            documents.put(companion, "class Companion {}", DocumentVersion.of(1))
            release.countDown()
            val capture = assertNotNull(service.captureCompletion(uri, source))
            val repair = assertNotNull(service.compileCompletionRepair(capture, "class Repaired {}", 1, 6))
            val delivery = repair.identity.capture.delivery
            server.didChange(
                DidChangeTextDocumentParams(
                    VersionedTextDocumentIdentifier(companion.toString(), 2),
                    listOf(TextDocumentContentChangeEvent("class Changed {}")),
                ),
            )
            assertFalse(repair.isCurrent())
            assertTrue(delivery.retain(), "the active query still owns its loader")
            delivery.leave(false)
            repair.close()
            assertFalse(delivery.retain(), "the edit should already have released the cache reservation")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `identical repairs share work and cancelling one waiter leaves the other`(): Unit = runBlocking {
        service.onDocumentOpened(uri)
        documents.put(uri, source, DocumentVersion.of(1))
        val firstCapture = assertNotNull(service.captureCompletion(uri, source))
        val secondCapture = assertNotNull(service.captureCompletion(uri, source))
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            service.compileCompletionRepair(firstCapture, "$source marker", 1, 6)
        }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            service.compileCompletionRepair(secondCapture, "$source marker", 1, 6)
        }
        first.cancel()
        release.countDown()
        assertNotNull(second.await()).close()
        assertEquals(1, calls.get())
    }

    @Test
    fun `completed current repair is reused until its source changes`(): Unit = runBlocking {
        service.onDocumentOpened(uri)
        documents.put(uri, source, DocumentVersion.of(1))
        release.countDown()
        val firstCapture = assertNotNull(service.captureCompletion(uri, source))
        val first = assertNotNull(service.compileCompletionRepair(firstCapture, "class Repaired {}", 1, 6))
        val secondCapture = assertNotNull(service.captureCompletion(uri, source))
        val second = assertNotNull(service.compileCompletionRepair(secondCapture, "class Repaired {}", 1, 6))

        assertSame(first.result, second.result)
        first.close()
        second.close()
        assertEquals(1, calls.get())

        documents.remove(uri)
        service.onDocumentOpened(uri)
        documents.put(uri, source, DocumentVersion.of(1))
        val freshCapture = assertNotNull(service.captureCompletion(uri, source))
        assertNotNull(service.compileCompletionRepair(freshCapture, "class Repaired {}", 1, 6)).close()
        assertEquals(2, calls.get(), "an equal-text reopen must not reuse the old repair")
    }

    @Test
    fun `completed repairs do not cross cursor phase or repair text`(): Unit = runBlocking {
        service.onDocumentOpened(uri)
        documents.put(uri, source, DocumentVersion.of(1))
        release.countDown()
        val capture = assertNotNull(service.captureCompletion(uri, source))
        val first = assertNotNull(service.compileCompletionRepair(capture, "class Repaired {}", 1, 6))
        val cursor = assertNotNull(service.compileCompletionRepair(capture, "class Repaired {}", 1, 7))
        val text = assertNotNull(service.compileCompletionRepair(capture, "class Other {}", 1, 7))
        val phase = assertNotNull(service.compileCompletionRepair(capture, "class Other {}", 1, 7, Phases.CONVERSION))

        assertEquals(4, calls.get())
        assertTrue(listOf(first, cursor, text, phase).all { it.isCurrent() })
        listOf(first, cursor, text, phase).forEach { it.close() }
    }

    @Test
    fun `different cursor phase and repair text do not share a producer`(): Unit = runBlocking {
        val entered = CountDownLatch(4)
        val unblock = CountDownLatch(1)
        val service = GroovyCompilationService(documentProvider = documents, workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    entered.countDown()
                    check(unblock.await(10, TimeUnit.SECONDS))
                    return delegate.parse(request)
                }
            }
        })
        try {
            service.onDocumentOpened(uri)
            documents.put(uri, source, DocumentVersion.of(1))
            val capture = assertNotNull(service.captureCompletion(uri, source))
            val jobs = listOf(
                async(start = CoroutineStart.UNDISPATCHED) {
                    service.compileCompletionRepair(capture, "class A {}", 0, 0)
                },
                async(start = CoroutineStart.UNDISPATCHED) {
                    service.compileCompletionRepair(capture, "class A {}", 0, 1)
                },
                async(start = CoroutineStart.UNDISPATCHED) {
                    service.compileCompletionRepair(capture, "class B {}", 0, 0)
                },
                async(start = CoroutineStart.UNDISPATCHED) {
                    service.compileCompletionRepair(capture, "class A {}", 0, 0, Phases.CONVERSION)
                },
            )
            assertTrue(entered.await(10, TimeUnit.SECONDS), "distinct repairs must all start")
            unblock.countDown()
            jobs.forEach { assertNotNull(it.await()).close() }
        } finally {
            unblock.countDown()
            service.shutdown()
        }
    }

    @Test
    fun `an edit retires held repair and a fresh repair cannot reuse it`(): Unit = runBlocking {
        service.onDocumentOpened(uri)
        documents.put(uri, source, DocumentVersion.of(1))
        val capture = assertNotNull(service.captureCompletion(uri, source))
        val old = async(start = CoroutineStart.UNDISPATCHED) {
            service.compileCompletionRepair(capture, "$source marker", 1, 6)
        }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        val edited = "$source\n"
        documents.put(uri, edited, DocumentVersion.of(2))
        service.invalidateCache(uri)
        val fresh = assertNotNull(service.captureCompletion(uri, edited))
        release.countDown()
        assertNull(old.await())
        assertNotNull(service.compileCompletionRepair(fresh, "$edited marker", 1, 6)).close()
        assertEquals(2, calls.get())
    }
}
