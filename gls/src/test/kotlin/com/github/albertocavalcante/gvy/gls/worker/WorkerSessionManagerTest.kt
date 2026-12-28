// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.worker

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.test.TEST_GROOVY_VERSION
import com.github.albertocavalcante.gvy.gls.test.parseGroovyVersion
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionInfo
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionRange
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionSource
import com.github.albertocavalcante.nativeapi.AstBuildOrigins
import com.github.albertocavalcante.nativeapi.CompilationWork
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import com.github.albertocavalcante.nativeapi.StubRetryReasons
import com.google.gson.Gson
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WorkerSessionManagerTest {

    @Test
    fun `select uses worker session when set`() {
        val defaultResult = resultWithWork(null)
        val workerResult = resultWithWork(null)
        val defaultSession = StubSession(defaultResult)
        val workerSession = StubSession(workerResult)
        val manager = WorkerSessionManager(
            defaultSession = defaultSession,
            sessionFactory = { workerSession },
        )
        val request = ParseRequest(URI.create("file:///test.groovy"), "class Test {}")

        manager.select(TEST_GROOVY_VERSION, descriptor("worker"))
        val result = manager.parse(request)

        assertSame(workerResult, result)
        assertSame(request, workerSession.lastRequest)
    }

    @Test
    fun `select falls back to default session when cleared`() {
        val defaultResult = resultWithWork(null)
        val workerResult = resultWithWork(null)
        val defaultSession = StubSession(defaultResult)
        val workerSession = StubSession(workerResult)
        val manager = WorkerSessionManager(
            defaultSession = defaultSession,
            sessionFactory = { workerSession },
        )
        val request = ParseRequest(URI.create("file:///test.groovy"), "class Test {}")

        manager.select(TEST_GROOVY_VERSION, descriptor("worker"))
        manager.select(TEST_GROOVY_VERSION, null)
        val result = manager.parse(request)

        assertSame(defaultResult, result)
        assertSame(request, defaultSession.lastRequest)
    }

    @Test
    fun `select reports a change only when the selected worker differs`() {
        val manager =
            WorkerSessionManager(StubSession(resultWithWork(null)), sessionFactory = {
                StubSession(resultWithWork(null))
            })

        assertTrue(manager.select(TEST_GROOVY_VERSION, descriptor("worker")))
        assertFalse(manager.select(TEST_GROOVY_VERSION, descriptor("worker")))
        assertEquals(descriptor("worker"), manager.selectedWorker)
        assertTrue(manager.select(TEST_GROOVY_VERSION, null))
        assertNull(manager.selectedWorker)
        assertFalse(manager.select(TEST_GROOVY_VERSION, null))
    }

    @Test
    fun `moving between the built-in worker and none is no change`() {
        val manager =
            WorkerSessionManager(StubSession(resultWithWork(null)), sessionFactory = {
                StubSession(resultWithWork(null))
            })
        val builtIn = defaultWorkerDescriptors().single()

        manager.select(TEST_GROOVY_VERSION, builtIn)

        assertFalse(manager.select(TEST_GROOVY_VERSION, null))
        assertNull(manager.selectedWorker)
        assertFalse(manager.select(TEST_GROOVY_VERSION, builtIn))
    }

    @Test
    fun `a version is selected together with its worker`() {
        val manager =
            WorkerSessionManager(StubSession(resultWithWork(null)), sessionFactory = {
                StubSession(resultWithWork(null))
            })
        val groovy3 = GroovyVersionInfo(parseGroovyVersion("3.0.0"), GroovyVersionSource.RUNTIME)

        assertTrue(manager.select(groovy3, descriptor("worker")))
        assertEquals(groovy3, manager.selectedVersion)
        assertTrue(manager.select(TEST_GROOVY_VERSION, descriptor("other")))

        assertEquals(TEST_GROOVY_VERSION, manager.selectedVersion)
        assertEquals(descriptor("other"), manager.selectedWorker)
    }

    @Test
    fun `counts captured and selected session dispatches including failures`() {
        val result = resultWithWork(null)
        val failing = object : WorkerSession {
            override fun parse(request: ParseRequest): ParseResult = error("private failure")
        }
        val manager = WorkerSessionManager(StubSession(result), sessionFactory = { failing })
        val captured = manager.current()
        val request = ParseRequest(
            URI.create("file:///private.groovy"),
            "private source",
            workspaceSources = listOf(java.nio.file.Path.of("/private/one"), java.nio.file.Path.of("/private/two")),
            openSources = mapOf(URI.create("file:///private/open") to "private buffer"),
        )

        captured.parse(request)
        manager.select(TEST_GROOVY_VERSION, descriptor("worker"))
        kotlin.test.assertFailsWith<IllegalStateException> { manager.parse(request) }

        assertEquals(2L, manager.stats().parseDispatches)
        assertEquals(4L, manager.stats().workspaceSourceEntries)
        assertEquals(2L, manager.stats().openSourceEntries)
        assertFalse(manager.stats().compilerInternalsCovered)
    }

    @Test
    fun `concurrent dispatches accumulate and expose no input text`() {
        val manager =
            WorkerSessionManager(StubSession(resultWithWork(null)), sessionFactory = {
                StubSession(resultWithWork(null))
            })
        val request = ParseRequest(URI.create("file:///secret.groovy"), "secret content")
        val executor = Executors.newFixedThreadPool(4)
        try {
            val jobs = (1..100).map { executor.submit { manager.parse(request) } }
            jobs.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }

        assertEquals(100L, manager.stats().parseDispatches)
        assertEquals(DispatchCoverage(missing = 100), manager.stats().dispatchCoverage)
        val json = Gson().toJson(manager.stats())
        assertFalse(json.contains("secret"))
        assertEquals(
            setOf(
                "parseDispatches",
                "workspaceSourceEntries",
                "openSourceEntries",
                "measuredDispatches",
                "dispatchCoverage",
                "compilerInternalsCovered",
            ),
            com.google.gson.JsonParser.parseString(json).asJsonObject.keySet(),
        )
    }

    @Test
    fun `measured dispatches sum native work across selected sessions`() {
        val first = CompilationWork(2, 3, 2, 1, 0, 0, 0)
        val second = CompilationWork(4, 5, 4, 0, 1, 1, 1)
        val manager = WorkerSessionManager(StubSession(resultWithWork(first))) { StubSession(resultWithWork(second)) }
        val request = ParseRequest(URI.create("file:///private.groovy"), "private source")
        assertFalse(manager.stats().compilerInternalsCovered)
        assertNull(manager.stats().compilerWork)
        manager.current().parse(request)
        manager.select(TEST_GROOVY_VERSION, descriptor("zero"))
        manager.parse(request)

        val stats = manager.stats()
        assertEquals(2L, stats.measuredDispatches)
        assertEquals(CompilationWork(6, 8, 6, 1, 1, 1, 1), stats.compilerWork)
        assertTrue(stats.compilerInternalsCovered)
        val json = Gson().toJsonTree(stats).asJsonObject
        assertFalse(json.toString().contains("private"))
        assertEquals(
            setOf(
                "compilerAttempts",
                "astBuildsStarted",
                "astBuildsCompleted",
                "stubRetries",
                "exclusionRetries",
                "conversionRetries",
                "overflowRetries",
            ),
            json.getAsJsonObject("compilerWork").keySet(),
        )
    }

    @Test
    fun `stub reasons must partition retries and aggregate once per round`() {
        val reasons = StubRetryReasons(unresolved = 1, correction = 1, locatorCap = 1, mixed = 1)
        val measured = CompilationWork(5, 5, 5, 4, 0, 0, 0, stubReasons = reasons)
        val manager = WorkerSessionManager(StubSession(resultWithWork(measured))) {
            StubSession(resultWithWork(measured.copy(stubReasons = reasons.copy(mixed = -1))))
        }
        val request = ParseRequest(URI.create("file:///private.groovy"), "private source")
        repeat(2) { manager.parse(request) }
        assertEquals(StubRetryReasons(2, 2, 2, 2), manager.stats().compilerWork?.stubReasons)
        manager.select(TEST_GROOVY_VERSION, descriptor("invalid"))
        manager.parse(request)
        assertFalse(manager.stats().compilerInternalsCovered)
        assertEquals(2L, manager.stats().measuredDispatches)
    }

    @Test
    fun `origin totals exclude malformed counts and become unavailable after an older result`() {
        val counts = AstBuildOrigins(requested = 1, generated = 2)
        val measured = CompilationWork(1, 3, 3, 0, 0, 0, 0, counts)
        val manager = WorkerSessionManager(StubSession(resultWithWork(measured))) {
            StubSession(resultWithWork(measured.copy(astOrigins = null)))
        }
        val request = ParseRequest(URI.create("file:///private.groovy"), "private source")
        repeat(2) { manager.parse(request) }
        assertEquals(AstBuildOrigins(requested = 2, generated = 4), manager.stats().compilerWork?.astOrigins)
        val json = Gson().toJsonTree(manager.stats()).asJsonObject
        val origins = json.getAsJsonObject("compilerWork").getAsJsonObject("astOrigins")
        assertEquals(setOf("requested", "open", "workspace", "located", "generated", "other"), origins.keySet())
        assertEquals(2L, origins.get("requested").asLong)
        assertEquals(4L, origins.get("generated").asLong)
        assertFalse(json.toString().contains("private"))

        manager.select(TEST_GROOVY_VERSION, descriptor("legacy"))
        manager.parse(request)
        assertNull(manager.stats().compilerWork?.astOrigins)
        assertEquals(9L, manager.stats().compilerWork?.astBuildsCompleted)

        val malformed =
            listOf(counts.copy(open = -1), counts.copy(located = Long.MAX_VALUE), counts.copy(generated = 0))
        for (invalid in malformed) {
            val bad = WorkerSessionManager(StubSession(resultWithWork(measured.copy(astOrigins = invalid)))) {
                error("unused")
            }
            bad.parse(request)
            assertNull(bad.stats().compilerWork)
            assertFalse(bad.stats().compilerInternalsCovered)
        }
    }

    @Test
    fun `a measured zero remains distinct from unavailable work`() {
        val zero = CompilationWork(0, 0, 0, 0, 0, 0, 0)
        val manager = WorkerSessionManager(StubSession(resultWithWork(zero))) { error("unused") }
        manager.parse(ParseRequest(URI.create("file:///t"), ""))

        assertEquals(1L, manager.stats().measuredDispatches)
        assertEquals(zero, manager.stats().compilerWork)
        assertTrue(manager.stats().compilerInternalsCovered)
    }

    @Test
    fun `missing failed and cancelled dispatches make aggregate coverage incomplete`() {
        val manager = WorkerSessionManager(StubSession(resultWithWork(CompilationWork(1, 1, 1, 0, 0, 0, 0)))) {
            when (it.id) {
                "unknown" -> StubSession(resultWithWork(null))
                "failed" -> object : WorkerSession {
                    override fun parse(request: ParseRequest): ParseResult = error("private error")
                }
                else -> object : WorkerSession {
                    override fun parse(request: ParseRequest): ParseResult = throw CancellationException("private")
                }
            }
        }
        val request = ParseRequest(URI.create("file:///private.groovy"), "private source")
        manager.parse(request)
        manager.select(TEST_GROOVY_VERSION, descriptor("unknown"))
        manager.parse(request)
        manager.select(TEST_GROOVY_VERSION, descriptor("failed"))
        kotlin.test.assertFailsWith<IllegalStateException> { manager.parse(request) }
        manager.select(TEST_GROOVY_VERSION, descriptor("cancelled"))
        kotlin.test.assertFailsWith<CancellationException> { manager.parse(request) }

        val stats = manager.stats()
        assertEquals(4L, stats.parseDispatches)
        assertEquals(
            DispatchCoverage(missing = 1, failed = 1, cancelled = 1, workerChanges = 3),
            stats.dispatchCoverage,
        )
        assertFalse(Gson().toJson(stats).contains("private"))
        assertEquals(1L, stats.measuredDispatches)
        assertEquals(CompilationWork(1, 1, 1, 0, 0, 0, 0), stats.compilerWork)
        assertFalse(stats.compilerInternalsCovered)
    }

    @Test
    fun `malformed worker work is unavailable rather than negative or complete`() {
        val manager = WorkerSessionManager(StubSession(resultWithWork(CompilationWork(-1, 0, 0, 0, 0, 0, 0)))) {
            error("unused")
        }
        manager.parse(ParseRequest(URI.create("file:///t"), ""))

        assertEquals(0L, manager.stats().measuredDispatches)
        assertEquals(DispatchCoverage(invalid = 1), manager.stats().dispatchCoverage)
        assertNull(manager.stats().compilerWork)
        assertFalse(manager.stats().compilerInternalsCovered)
    }

    @Test
    fun `retry counts must account for subsequent compiler attempts without overflowing`() {
        val malformed = listOf(
            CompilationWork(0, 0, 0, 1, 0, 0, 0),
            CompilationWork(2, 0, 0, 0, 0, 0, 0),
            CompilationWork(1, 0, 0, Long.MAX_VALUE, Long.MAX_VALUE, 2, 0),
        )
        for (work in malformed) {
            val manager = WorkerSessionManager(StubSession(resultWithWork(work))) { error("unused") }
            manager.parse(ParseRequest(URI.create("file:///t"), ""))
            assertNull(manager.stats().compilerWork)
            assertFalse(manager.stats().compilerInternalsCovered)
        }
    }

    @Test
    fun `actual native parser work reaches session statistics`() {
        val manager = WorkerSessionManager(InProcessWorkerSession(GroovyParserFacade())) { error("unused") }
        val result = manager.parse(
            ParseRequest(
                URI.create("file:///Native.groovy"),
                "class Native { MissingThing value }",
                compilePhase = org.codehaus.groovy.control.Phases.CANONICALIZATION,
            ),
        )

        assertEquals(result.compilationWork, manager.stats().compilerWork)
        assertEquals(2L, manager.stats().compilerWork?.compilerAttempts)
        assertEquals(1L, manager.stats().compilerWork?.stubRetries)
        assertEquals(1L, manager.stats().measuredDispatches)
        assertTrue(manager.stats().compilerInternalsCovered)
        result.compilationUnit.classLoader.close()
    }

    @Test
    fun `overflow omits the aggregate and does not claim coverage`() {
        val large = CompilationWork(Long.MAX_VALUE, 0, 0, Long.MAX_VALUE - 1, 0, 0, 0)
        val manager = WorkerSessionManager(StubSession(resultWithWork(large))) {
            StubSession(resultWithWork(CompilationWork(1, 0, 0, 0, 0, 0, 0)))
        }
        val request = ParseRequest(URI.create("file:///t"), "")
        manager.parse(request)
        manager.select(TEST_GROOVY_VERSION, descriptor("overflow"))
        manager.parse(request)

        assertEquals(2L, manager.stats().measuredDispatches)
        assertEquals(true, manager.stats().dispatchCoverage?.overflowed)
        assertNull(manager.stats().compilerWork)
        assertFalse(manager.stats().compilerInternalsCovered)
    }

    @Test
    fun `in flight work is uncovered until its measured result arrives`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val work = CompilationWork(1, 1, 1, 0, 0, 0, 0)
        val manager = WorkerSessionManager(object : WorkerSession {
            override fun parse(request: ParseRequest): ParseResult {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                return resultWithWork(work)
            }
        }) { error("unused") }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit { manager.parse(ParseRequest(URI.create("file:///t"), "class T {}")) }
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            assertEquals(DispatchCoverage(inFlight = 1), manager.stats().dispatchCoverage)
            assertEquals(1L, manager.stats().parseDispatches)
            assertEquals(0L, manager.stats().measuredDispatches)
            assertNull(manager.stats().compilerWork)
            assertFalse(manager.stats().compilerInternalsCovered)
            release.countDown()
            future.get(10, TimeUnit.SECONDS)
            assertEquals(work, manager.stats().compilerWork)
            assertEquals(DispatchCoverage(), manager.stats().dispatchCoverage)
            assertTrue(manager.stats().compilerInternalsCovered)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `a cancelled parse stays accounted for across later successful dispatches and worker changes`() {
        val work = CompilationWork(1, 1, 1, 0, 0, 0, 0)
        val cancellation = CancellationException("private message")
        val manager = WorkerSessionManager(StubSession(resultWithWork(work))) {
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult = throw cancellation
            }
        }
        val request = ParseRequest(URI.create("file:///private.groovy"), "")
        manager.select(TEST_GROOVY_VERSION, descriptor("other"))
        assertSame(cancellation, kotlin.test.assertFailsWith<CancellationException> { manager.parse(request) })
        manager.select(TEST_GROOVY_VERSION, null)
        manager.select(TEST_GROOVY_VERSION, null)
        val before = manager.stats()
        assertEquals(DispatchCoverage(cancelled = 1, workerChanges = 2), before.dispatchCoverage)
        manager.parse(request)
        val after = manager.stats()
        assertFalse(after.compilerInternalsCovered)
        assertEquals(before.dispatchCoverage, after.dispatchCoverage)
        assertEquals(work, after.compilerWork)
        assertEquals(1L, after.measuredDispatches)
        assertEquals(2L, after.parseDispatches)
    }

    @Test
    fun `a captured session still contributes to server instance totals after selection changes`() {
        val work = CompilationWork(1, 1, 1, 0, 0, 0, 0)
        val manager = WorkerSessionManager(StubSession(resultWithWork(work))) { StubSession(resultWithWork(null)) }
        val captured = manager.current()
        manager.select(TEST_GROOVY_VERSION, descriptor("new"))
        val before = manager.stats()

        captured.parse(ParseRequest(URI.create("file:///t"), ""))
        val after = manager.stats()

        assertEquals(DispatchCoverage(workerChanges = 1), before.dispatchCoverage)
        assertEquals(before.dispatchCoverage, after.dispatchCoverage)
        assertEquals(work, after.compilerWork)
        assertEquals(1L, after.measuredDispatches)
    }

    private fun resultWithWork(work: CompilationWork?): ParseResult = mockk {
        every { compilationWork } returns work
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
