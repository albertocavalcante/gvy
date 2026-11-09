package com.github.albertocavalcante.gvy.gls.compilation

import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.management.ManagementFactory
import java.lang.management.ThreadMXBean
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AtomicInvalidationOwnershipTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `a current publisher cannot slip between separate artifact clear steps`(): Unit = runBlocking {
        val fixture = ArtifactOwnershipFixture(directory, Dispatchers.IO)
        fixture.service.compile(fixture.uri, fixture.content)
        val cache = fixture.service.compilationCacheService
        val cacheCleared = CountDownLatch(1)
        val finishClear = CountDownLatch(1)
        val publisherEntered = CountDownLatch(1)
        val suffix = System.identityHashCode(fixture)
        val clearName = "gvy-artifact-clear-$suffix"
        val publishName = "gvy-artifact-publish-$suffix"
        val clearThread = AtomicReference<Thread>()
        val publishThread = AtomicReference<Thread>()
        val clearer = Executors.newSingleThreadExecutor { Thread(it, clearName).also(clearThread::set) }
        val publisher = Executors.newSingleThreadExecutor { Thread(it, publishName).also(publishThread::set) }
        var primaryFailure: Throwable? = null
        try {
            runCatching {
                mockkObject(cache)
                every { cache.clear() } answers {
                    callOriginal()
                    cacheCleared.countDown()
                    assertTrue(finishClear.await(10, TimeUnit.SECONDS), "Release the paused invalidation")
                }
                val invalidation = clearer.submit { fixture.service.clearCaches() }
                assertTrue(cacheCleared.await(10, TimeUnit.SECONDS), "Reach the actual post-cache-clear boundary")
                val currentSource = "class Example { String currentMember }"
                val publication = publisher.submit(Callable {
                    publisherEntered.countDown()
                    runBlocking { assertTrue(fixture.service.compile(fixture.uri, currentSource).isSuccess) }
                    // Capture before A can resume: otherwise a later lookup could hide the partial clear.
                    fixture.assertPublished(currentSource, "currentMember")
                })
                assertTrue(publisherEntered.await(10, TimeUnit.SECONDS), "The actual publisher must enter")
                val bean = ManagementFactory.getThreadMXBean()
                assertTrue(bean.isObjectMonitorUsageSupported)
                // Coroutine debug mode may temporarily append an ID to a blocked actor's name.
                val clearId = assertNotNull(clearThread.get()).id
                val publishId = assertNotNull(publishThread.get()).id
                val appMonitors = assertNotNull(bean.getThreadInfo(longArrayOf(clearId), true, false).single())
                    .lockedMonitors.filter {
                        it.lockedStackFrame?.className?.startsWith(
                            "com.github.albertocavalcante.gvy.gls.compilation.",
                        ) == true
                    }.map { MonitorKey(it.className, it.identityHashCode) }.toSet()
                assertTrue(appMonitors.isNotEmpty(), "Observe an actual application coherence monitor, not a mock lock")

                awaitCompletionOrAppBlocking(publication, bean, clearId, publishId, appMonitors)
                finishClear.countDown()
                invalidation.get(10, TimeUnit.SECONDS)
                val expected = publication.get(10, TimeUnit.SECONDS)

                fixture.assertSamePublication(expected)
                fixture.assertPublished(currentSource, "currentMember")
            }.onFailure { primaryFailure = it }.getOrThrow()
        } finally {
            finishClear.countDown()
            cleanup(primaryFailure, clearer, publisher, cache)
        }
    }

    private data class MonitorKey(val className: String, val identity: Int)

    /**
     * A timeout is only failure. Passing progress is either a completed publisher or positive JVM
     * evidence that it is blocked by A's application monitor. Arbitrary BLOCKED/mock-lock states
     * cannot release A and accidentally let the unfenced baseline pass. This fixture intentionally
     * observes the intrinsic-monitor coordination used by the facade's invalidation boundary.
     */
    private fun awaitCompletionOrAppBlocking(
        publication: Future<*>,
        bean: ThreadMXBean,
        clearId: Long,
        publishId: Long,
        appMonitors: Set<MonitorKey>,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!publication.isDone) {
            val info = assertNotNull(bean.getThreadInfo(publishId))
            val lock = info.lockInfo?.let { MonitorKey(it.className, it.identityHashCode) }
            if (info.threadState == Thread.State.BLOCKED && info.lockOwnerId == clearId && lock in appMonitors) return
            assertTrue(System.nanoTime() < deadline, "Publisher neither completed nor blocked on A's app boundary: $info")
            Thread.yield()
        }
    }

    private fun stop(executor: ExecutorService) {
        executor.shutdown()
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS), "Stop the fixture-owned actor")
        }
    }

    private fun cleanup(
        primary: Throwable?,
        clearer: ExecutorService,
        publisher: ExecutorService,
        cache: CompilationCacheService,
    ) {
        val actions = listOf<() -> Unit>({ stop(clearer) }, { stop(publisher) }, { unmockkObject(cache) })
        val failures = actions.mapNotNull { runCatching(it).exceptionOrNull() }
        val first = primary ?: failures.firstOrNull() ?: return
        failures.filter { it !== first }.forEach(first::addSuppressed)
        if (primary == null) throw first
    }
}
