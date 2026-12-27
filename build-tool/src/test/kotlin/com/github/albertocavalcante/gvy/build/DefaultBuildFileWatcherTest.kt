// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchEvent
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

private const val POLLING_SKIP_REASON =
    "The polling WatchService reports a replaced directory as ENTRY_MODIFY, not DELETE/CREATE (#2554)"

/**
 * Whether the default WatchService reports a watched directory's replacement as DELETE/CREATE events. The JDK's
 * PollingWatchService (macOS) compares path snapshots, so `rm dir; mkdir dir` within one poll interval appears only as
 * ENTRY_MODIFY of `dir`. Its keys are path-based and keep watching the new directory, so the re-registration these
 * tests prove is needed only by inode-based services such as Linux inotify.
 */
private fun reportsDirectoryReplacement(): Boolean =
    FileSystems.getDefault().newWatchService().use { it.javaClass.name != "sun.nio.fs.PollingWatchService" }

class DefaultBuildFileWatcherTest {

    @TempDir
    lateinit var tempDir: Path

    private val testScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var watcher: DefaultBuildFileWatcher? = null

    @AfterEach
    fun cleanup() {
        watcher?.stopWatching()
        testScope.cancel()
    }

    @Test
    fun `should detect build gradle file creation`(): Unit = runBlocking {
        val events = CopyOnWriteArrayList<Path>()
        val latch = CountDownLatch(1)

        watcher = DefaultBuildFileWatcher(
            logLabel = "Test",
            coroutineScope = testScope,
            onBuildFileChanged = {
                events.add(it)
                latch.countDown()
            },
            buildFileNames = setOf("build.gradle"),
            debounceDelayMs = 50, // Short delay for testing
        ).also { it.startWatching(tempDir) }

        // Create file
        tempDir.resolve("build.gradle").writeText("// new file")

        // Wait for event
        assertTrue(latch.await(5, TimeUnit.SECONDS), "Timed out waiting for file creation event")
        assertTrue(events.isNotEmpty())
        assertTrue(events.all { it == tempDir })
    }

    @Test
    fun `should detect build gradle modification`(): Unit = runBlocking {
        // Create file first
        val buildFile = tempDir.resolve("build.gradle")
        buildFile.writeText("// initial")

        val events = CopyOnWriteArrayList<Path>()
        val latch = CountDownLatch(1)

        watcher = DefaultBuildFileWatcher(
            logLabel = "Test",
            coroutineScope = testScope,
            onBuildFileChanged = {
                events.add(it)
                latch.countDown()
            },
            buildFileNames = setOf("build.gradle"),
            debounceDelayMs = 50,
        ).also { it.startWatching(tempDir) }

        // Modify file
        buildFile.writeText("// modified")

        assertTrue(latch.await(5, TimeUnit.SECONDS), "Timed out waiting for file modification event")
        assertTrue(events.isNotEmpty())
        assertTrue(events.all { it == tempDir })
    }

    @Test
    fun `deleting a build file triggers refresh`() {
        val buildFile = tempDir.resolve("build.gradle")
        buildFile.writeText("// initial")
        val changed = CountDownLatch(1)
        watcher = DefaultBuildFileWatcher(
            logLabel = "Test",
            coroutineScope = testScope,
            onBuildFileChanged = { changed.countDown() },
            buildFileNames = setOf("build.gradle"),
            debounceDelayMs = 50,
        ).also { it.startWatching(tempDir) }

        buildFile.deleteExisting()

        assertTrue(changed.await(5, TimeUnit.SECONDS), "Deleting a build file must trigger refresh")
    }

    @Test
    fun `client and native build events coalesce while source changes are ignored`(): Unit = runBlocking {
        val events = CopyOnWriteArrayList<Path>()
        val changed = CountDownLatch(1)
        watcher = DefaultBuildFileWatcher(
            logLabel = "Test",
            coroutineScope = testScope,
            onBuildFileChanged = {
                events.add(it)
                changed.countDown()
            },
            buildFileNames = setOf("build.gradle"),
            debounceDelayMs = 200,
        ).also { it.startWatching(tempDir) }

        watcher?.onFileChanged(tempDir.resolve("src/Main.groovy"))
        tempDir.resolve("build.gradle").writeText("// changed")
        watcher?.onFileChanged(tempDir.resolve("build.gradle"))

        assertTrue(changed.await(5, TimeUnit.SECONDS))
        delay(500)
        assertEquals(listOf(tempDir), events)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `overflow schedules a conservative refresh`() {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val events = mutableListOf<Path>()
        val sessionScope = CoroutineScope(SupervisorJob())
        val session = DefaultBuildFileWatcher.WatchSession(
            mockk(relaxed = true),
            sessionScope,
            BuildFileChangeDebouncer(sessionScope, dispatcher, 0) { path, _ -> events.add(path) },
            ConcurrentHashMap(),
        )
        val event = mockk<WatchEvent<Any>>()
        every { event.kind() } returns StandardWatchEventKinds.OVERFLOW
        val subject = DefaultBuildFileWatcher("Test", testScope, {}, setOf("build.gradle"))

        subject.processWatchEvent(event, tempDir, session)
        scheduler.advanceUntilIdle()

        assertEquals(listOf(tempDir), events)
        session.close()
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `overflow in a known nested directory refreshes the workspace root`() {
        val scheduler = TestCoroutineScheduler()
        val sessionScope = CoroutineScope(SupervisorJob())
        val events = mutableListOf<Path>()
        val session = DefaultBuildFileWatcher.WatchSession(
            mockk(relaxed = true),
            sessionScope,
            BuildFileChangeDebouncer(sessionScope, StandardTestDispatcher(scheduler), 0) { path, _ ->
                events.add(path)
            },
            ConcurrentHashMap(),
            tempDir,
        )
        val subject = DefaultBuildFileWatcher(
            "Gradle",
            testScope,
            {},
            BuildFilePatterns(setOf("build.gradle"), rootRelativeInputs = setOf("gradle/libs.versions.toml")),
        )
        val event = mockk<WatchEvent<Any>>()
        every { event.kind() } returns StandardWatchEventKinds.OVERFLOW
        subject.processWatchEvent(event, tempDir.resolve("gradle"), session)
        scheduler.advanceUntilIdle()
        assertEquals(listOf(tempDir), events)
        session.close()
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `synthetic native and client events share one debounced workspace refresh`() {
        val scheduler = TestCoroutineScheduler()
        val standard = StandardTestDispatcher(scheduler)
        val dispatches = AtomicInteger()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                dispatches.incrementAndGet()
                standard.dispatch(context, block)
            }
        }
        val events = mutableListOf<Path>()
        val file = tempDir.resolve("gradle.properties")
        file.writeText("existing=true")
        val subject = DefaultBuildFileWatcher(
            "Gradle",
            testScope,
            { events.add(it) },
            setOf("gradle.properties"),
            // No delay: this dispatcher does not implement Delay, so delay() would run on real time, outside the
            // scheduler. The second submit still cancels the first before it runs, which is the coalescing under test.
            debounceDelayMs = 0,
            dispatcher = dispatcher,
        )
        watcher = subject
        subject.startWatching(tempDir)
        val session = checkNotNull(subject.session.value)
        val event = mockk<WatchEvent<Path>>()
        every { event.kind() } returns StandardWatchEventKinds.ENTRY_MODIFY
        every { event.context() } returns Path.of("gradle.properties")

        subject.processWatchEvent(event, tempDir, session)
        assertEquals(1, dispatches.get(), "Synthetic native event must enter the shared debouncer")
        subject.onFileChanged(file)
        assertEquals(2, dispatches.get(), "Client event must also enter the shared debouncer")
        scheduler.advanceUntilIdle()

        assertEquals(listOf(tempDir), events)
    }

    @Test
    fun `a watched directory recreated in one batch is watched again`() {
        assumeTrue(reportsDirectoryReplacement(), POLLING_SKIP_REASON)
        val nested = Files.createDirectory(tempDir.resolve("gradle"))
        val refreshes = Semaphore(0)
        watcher = DefaultBuildFileWatcher(
            logLabel = "Test",
            coroutineScope = testScope,
            onBuildFileChanged = { refreshes.release() },
            patterns = BuildFilePatterns(
                setOf("build.gradle"),
                rootRelativeInputs = setOf("gradle/libs.versions.toml"),
            ),
            debounceDelayMs = 50,
        ).also { it.startWatching(tempDir) }

        Files.delete(nested)
        Files.createDirectory(nested)
        assertTrue(refreshes.tryAcquire(5, TimeUnit.SECONDS), "Recreating the directory must refresh")
        while (refreshes.tryAcquire(500, TimeUnit.MILLISECONDS)) {
            // Drain trailing coalesced refreshes so only the file change below can satisfy the next wait.
        }
        nested.resolve("libs.versions.toml").writeText("[versions]")

        assertTrue(
            refreshes.tryAcquire(5, TimeUnit.SECONDS),
            "A file in the recreated directory must be watched again",
        )
    }

    @Test
    fun `a watched directory replaced after a rename is watched again`() {
        assumeTrue(reportsDirectoryReplacement(), POLLING_SKIP_REASON)
        val nested = Files.createDirectory(tempDir.resolve("gradle"))
        val refreshes = Semaphore(0)
        watcher = DefaultBuildFileWatcher(
            logLabel = "Test",
            coroutineScope = testScope,
            onBuildFileChanged = { refreshes.release() },
            patterns = BuildFilePatterns(
                setOf("build.gradle"),
                rootRelativeInputs = setOf("gradle/libs.versions.toml"),
            ),
            debounceDelayMs = 50,
        ).also { it.startWatching(tempDir) }

        // The old key follows the moved directory and stays valid.
        Files.move(nested, tempDir.resolve("gradle.bak"))
        Files.createDirectory(nested)
        assertTrue(refreshes.tryAcquire(5, TimeUnit.SECONDS), "Replacing the directory must refresh")
        while (refreshes.tryAcquire(500, TimeUnit.MILLISECONDS)) {
            // Drain trailing coalesced refreshes so only the file change below can satisfy the next wait.
        }
        nested.resolve("libs.versions.toml").writeText("[versions]")

        assertTrue(
            refreshes.tryAcquire(5, TimeUnit.SECONDS),
            "A file in the replacement directory must be watched",
        )
    }

    @Test
    fun `client events refresh after native watch registration fails`() {
        val changed = CountDownLatch(1)
        val missing = tempDir.resolve("missing")
        watcher = DefaultBuildFileWatcher(
            logLabel = "Test",
            coroutineScope = testScope,
            onBuildFileChanged = { changed.countDown() },
            buildFileNames = setOf("build.gradle"),
            debounceDelayMs = 0,
        ).also { it.startWatching(missing) }

        watcher?.onFileChanged(missing.resolve("build.gradle"))

        assertTrue(changed.await(5, TimeUnit.SECONDS), "Client events must work when native registration fails")
    }

    @Test
    fun `client events refresh after the native watch loop ends`(): Unit = runBlocking {
        val root = Files.createDirectory(tempDir.resolve("watched"))
        val changed = CountDownLatch(1)
        watcher = DefaultBuildFileWatcher(
            logLabel = "Test",
            coroutineScope = testScope,
            onBuildFileChanged = { changed.countDown() },
            buildFileNames = setOf("build.gradle"),
            debounceDelayMs = 0,
        ).also { it.startWatching(root) }

        root.deleteExisting()
        withTimeout(10_000) {
            while (watcher?.isWatching() == true) delay(10)
        }
        watcher?.onFileChanged(root.resolve("build.gradle"))

        assertTrue(changed.await(5, TimeUnit.SECONDS), "Client events must outlive the native watch loop")
    }

    @Test
    fun `should ignore non-build files`(): Unit = runBlocking {
        val events = CopyOnWriteArrayList<Path>()

        watcher = DefaultBuildFileWatcher(
            logLabel = "Test",
            coroutineScope = testScope,
            onBuildFileChanged = { events.add(it) },
            buildFileNames = setOf("build.gradle"),
            debounceDelayMs = 50,
        ).also { it.startWatching(tempDir) }

        delay(200)

        // Modify ignored file
        tempDir.resolve("README.md").writeText("ignored")

        delay(500)
        assertTrue(events.isEmpty(), "Should ignore non-build files")
    }

    @Test
    fun `should stop watching`(): Unit = runBlocking {
        val events = CopyOnWriteArrayList<Path>()

        watcher = DefaultBuildFileWatcher(
            logLabel = "Test",
            coroutineScope = testScope,
            onBuildFileChanged = { events.add(it) },
            buildFileNames = setOf("build.gradle"),
            debounceDelayMs = 50,
        ).also { it.startWatching(tempDir) }

        assertTrue(watcher!!.isWatching())

        delay(200)
        watcher!!.stopWatching()
        delay(100)

        assertTrue(!watcher!!.isWatching())

        // Modify file - should be ignored
        tempDir.resolve("build.gradle").writeText("// modified")

        delay(500)
        assertTrue(events.isEmpty(), "Should not receive events after stopping")
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `stopping during callback dispatch cancels the unpublished callback`(): Unit = runBlocking {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = PausedFirstDispatch(StandardTestDispatcher(scheduler))
        val events = CopyOnWriteArrayList<Path>()
        watcher = DefaultBuildFileWatcher(
            logLabel = "Test",
            coroutineScope = testScope,
            onBuildFileChanged = { events.add(it) },
            buildFileNames = setOf("build.gradle"),
            debounceDelayMs = 0, // Isolate dispatch publication from the timer implementation.
            dispatcher = dispatcher,
        ).also { it.startWatching(tempDir) }
        val watchJob = generateSequence(checkNotNull(testScope.coroutineContext[Job])) {
            it.children.singleOrNull()
        }.last()

        try {
            tempDir.resolve("build.gradle").writeText("// changed")
            assertTrue(dispatcher.entered.await(10, TimeUnit.SECONDS), "Expected actual file event to dispatch")

            // launch() has entered dispatch but has not yet returned its Job to the watcher.
            watcher?.stopWatching()
            dispatcher.release.countDown()
            withTimeout(10_000) { watchJob.join() }
            assertEquals(0L, dispatcher.returned.count, "The paused dispatch must finish replaying")
            scheduler.advanceUntilIdle()

            assertTrue(events.isEmpty(), "A callback queued during stop must be cancelled with its watcher")
        } finally {
            dispatcher.release.countDown()
            watcher?.stopWatching()
        }
    }

    private class PausedFirstDispatch(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        private val first = AtomicBoolean(true)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (first.compareAndSet(true, false)) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "Callback dispatch was not released" }
            }
            delegate.dispatch(context, block)
            returned.countDown()
        }
    }

    @Test
    fun `registration failure can be followed by a valid watch`() {
        val changed = CountDownLatch(1)
        watcher = DefaultBuildFileWatcher(
            logLabel = "Test",
            coroutineScope = testScope,
            onBuildFileChanged = { changed.countDown() },
            buildFileNames = setOf("build.gradle"),
            debounceDelayMs = 0,
        )
        watcher?.startWatching(tempDir.resolve("missing"))
        assertFalse(watcher?.isWatching() == true)

        watcher?.startWatching(tempDir)
        tempDir.resolve("build.gradle").writeText("// changed")

        assertTrue(changed.await(5, TimeUnit.SECONDS), "A later valid session must detect changes")
        assertTrue(watcher?.isWatching() == true)
    }

    @Test
    fun `caller cancellation retires the session and prevents another start`(): Unit = runBlocking {
        watcher = DefaultBuildFileWatcher(
            logLabel = "Test",
            coroutineScope = testScope,
            onBuildFileChanged = {},
            buildFileNames = setOf("build.gradle"),
        ).also { it.startWatching(tempDir) }
        val watchJob = generateSequence(checkNotNull(testScope.coroutineContext[Job])) {
            it.children.singleOrNull()
        }.last()

        testScope.cancel()
        withTimeout(10_000) { watchJob.join() }

        assertFalse(watcher?.isWatching() == true)
        watcher?.startWatching(tempDir)
        assertFalse(watcher?.isWatching() == true)
    }

    @Test
    fun `session cancellation can reenter cleanup without cancelling a closed service key`() {
        val service = mockk<WatchService>()
        val key = mockk<WatchKey>()
        val closed = AtomicBoolean(false)
        every { service.close() } answers { closed.set(true) }
        every { key.cancel() } answers {
            if (closed.get()) throw ClosedWatchServiceException()
        }
        val session = watchSession(service, key)
        checkNotNull(session.scope.coroutineContext[Job]).invokeOnCompletion { session.close() }

        session.close()

        assertFalse(session.scope.isActive)
        assertTrue(session.keys.isEmpty())
        verify(exactly = 1) { key.cancel() }
        verify(exactly = 1) { service.close() }
    }

    @Test
    fun `concurrent session cleanup has one owner for key cancellation and service closure`() {
        val service = mockk<WatchService>()
        val key = mockk<WatchKey>()
        val closed = AtomicBoolean(false)
        val firstCancellation = AtomicBoolean(true)
        val cancelling = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { service.close() } answers { closed.set(true) }
        every { key.cancel() } answers {
            if (firstCancellation.compareAndSet(true, false)) {
                cancelling.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "Key cancellation was not released" }
            }
            if (closed.get()) throw ClosedWatchServiceException()
        }
        val session = watchSession(service, key)
        val closing = CompletableFuture.runAsync { session.close() }
        try {
            assertTrue(cancelling.await(10, TimeUnit.SECONDS), "Expected cleanup to begin cancelling its key")

            session.close()
        } finally {
            release.countDown()
            closing.get(10, TimeUnit.SECONDS)
        }

        assertFalse(session.scope.isActive)
        assertTrue(session.keys.isEmpty())
        verify(exactly = 1) { key.cancel() }
        verify(exactly = 1) { service.close() }
    }

    @Test
    fun `a competing close cancels callbacks even while the cleanup owner is paused`() {
        val service = mockk<WatchService>(relaxed = true)
        val key = mockk<WatchKey>(relaxed = true)
        val job = SupervisorJob(testScope.coroutineContext[Job])
        val firstAccess = AtomicBoolean(true)
        val cancelling = CountDownLatch(1)
        val release = CountDownLatch(1)
        val scope = object : CoroutineScope {
            override val coroutineContext: CoroutineContext
                get() {
                    if (firstAccess.compareAndSet(true, false)) {
                        cancelling.countDown()
                        check(release.await(10, TimeUnit.SECONDS)) { "Scope cancellation was not released" }
                    }
                    return job
                }
        }
        val session = watchSession(service, key, scope)
        val closing = CompletableFuture.runAsync { session.close() }
        try {
            assertTrue(cancelling.await(10, TimeUnit.SECONDS), "Expected the owner to begin scope cancellation")

            session.close()

            assertFalse(job.isActive, "Every close must cancel callbacks before returning")
        } finally {
            release.countDown()
            closing.get(10, TimeUnit.SECONDS)
        }

        verify(exactly = 1) { key.cancel() }
        verify(exactly = 1) { service.close() }
    }

    private fun watchSession(
        service: WatchService,
        key: WatchKey,
        scope: CoroutineScope = CoroutineScope(
            testScope.coroutineContext + SupervisorJob(testScope.coroutineContext[Job]),
        ),
    ): DefaultBuildFileWatcher.WatchSession = DefaultBuildFileWatcher.WatchSession(
        service,
        scope,
        BuildFileChangeDebouncer(scope, Dispatchers.IO, 0) { _, _ -> },
        ConcurrentHashMap(mapOf(key to tempDir)),
    )

    @Test
    fun `a callback can stop its own watcher without waiting on itself`() {
        val stopped = CountDownLatch(1)
        watcher = DefaultBuildFileWatcher(
            logLabel = "Test",
            coroutineScope = testScope,
            onBuildFileChanged = {
                watcher?.stopWatching()
                stopped.countDown()
            },
            buildFileNames = setOf("build.gradle"),
            debounceDelayMs = 0,
        ).also { it.startWatching(tempDir) }

        tempDir.resolve("build.gradle").writeText("// changed")

        assertTrue(stopped.await(5, TimeUnit.SECONDS), "Stopping from a callback must finish")
        assertFalse(watcher?.isWatching() == true)
    }

    @Test
    fun `failed startWatching leaves no active native watch session`() {
        val missingDir = tempDir.resolve("does-not-exist")
        val subject = DefaultBuildFileWatcher(
            logLabel = "Test",
            coroutineScope = testScope,
            onBuildFileChanged = {},
            buildFileNames = setOf("build.gradle"),
            debounceDelayMs = 0,
        )

        subject.startWatching(missingDir)

        assertFalse(subject.isWatching())
        assertNull(subject.session.value)
        subject.stopWatching()
    }
}
