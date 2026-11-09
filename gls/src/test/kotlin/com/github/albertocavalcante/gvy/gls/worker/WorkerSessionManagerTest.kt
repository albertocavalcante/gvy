package com.github.albertocavalcante.gvy.gls.worker

import com.github.albertocavalcante.gvy.gls.test.parseGroovyVersion
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionRange
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WorkerSessionManagerTest {

    @Test
    fun `select uses worker session when set`() {
        val defaultResult = mockk<ParseResult>()
        val workerResult = mockk<ParseResult>()
        val defaultSession = StubSession(defaultResult)
        val workerSession = StubSession(workerResult)
        val manager = WorkerSessionManager(
            defaultSession = defaultSession,
            sessionFactory = { workerSession },
        )
        val request = ParseRequest(URI.create("file:///test.groovy"), "class Test {}")

        manager.select(descriptor("worker"))
        val result = manager.parse(request)

        assertSame(workerResult, result)
        assertSame(request, workerSession.lastRequest)
    }

    @Test
    fun `select falls back to default session when cleared`() {
        val defaultResult = mockk<ParseResult>()
        val workerResult = mockk<ParseResult>()
        val defaultSession = StubSession(defaultResult)
        val workerSession = StubSession(workerResult)
        val manager = WorkerSessionManager(
            defaultSession = defaultSession,
            sessionFactory = { workerSession },
        )
        val request = ParseRequest(URI.create("file:///test.groovy"), "class Test {}")

        manager.select(descriptor("worker"))
        manager.select(null)
        val result = manager.parse(request)

        assertSame(defaultResult, result)
        assertSame(request, defaultSession.lastRequest)
    }

    @Test
    fun `selecting away and back cannot revive a captured worker lifetime`() {
        val defaultSession = StubSession(mockk())
        val manager = WorkerSessionManager(defaultSession) { StubSession(mockk()) }
        val original = manager.captureSnapshot()
        assertTrue(manager.isCurrent(original))

        manager.select(descriptor("worker"))
        manager.select(null)
        val current = manager.captureSnapshot()

        assertSame(original.session, current.session)
        assertFalse(manager.isCurrent(original))
        assertTrue(manager.isCurrent(current))
    }

    private class StubSession(private val result: ParseResult) : WorkerSession {
        var lastRequest: ParseRequest? = null

        override fun parse(request: ParseRequest): ParseResult {
            lastRequest = request
            return result
        }
    }

    private fun descriptor(id: String): WorkerDescriptor = WorkerDescriptor(
        id = id,
        supportedRange = GroovyVersionRange(parseGroovyVersion("1.0.0"), parseGroovyVersion("4.0.0")),
        capabilities = WorkerCapabilities(),
        connector = WorkerConnector.InProcess,
    )
}
