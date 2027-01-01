// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.compilation.WorkspaceCompilationResult
import com.github.albertocavalcante.gvy.gls.compilation.WorkspaceCompiler
import com.github.albertocavalcante.gvy.gls.compilation.WorkspaceManager
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.telemetry.StartupPhaseRecorder
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.eclipse.lsp4j.ProgressParams
import org.eclipse.lsp4j.WorkDoneProgressBegin
import org.eclipse.lsp4j.WorkDoneProgressEnd
import org.eclipse.lsp4j.services.LanguageClient
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Cancelling workspace indexing still ends the client's work-done progress, and stays cancelled (#1311). */
class WorkspaceIndexerCancellationTest {

    private data class RecordedStatus(
        val run: String,
        val health: Health,
        val quiescent: Boolean,
        val message: String?,
        val filesIndexed: Int?,
        val filesTotal: Int?,
    )

    private fun twoRunCompilation(
        firstUris: List<URI>,
        secondUris: List<URI>,
        onFirstIndex: suspend ((Int, Int) -> Unit) -> Unit,
    ): GroovyCompilationService {
        var callCount = 0
        val manager = mockk<WorkspaceManager> {
            every { getWorkspaceSourceUris() } answers { if (callCount++ == 0) firstUris else secondUris }
        }
        val workspaceCompiler = mockk<WorkspaceCompiler> {
            coEvery { compileStartup(any(), any()) } coAnswers {
                secondArg<() -> Unit>()()
                WorkspaceCompilationResult(emptySet(), emptyList(), true)
            }
        }
        return mockk {
            every { workspaceManager } returns manager
            every { getWorkspaceCompiler() } returns workspaceCompiler
            coEvery { indexAllWorkspaceSources(firstUris, any()) } coAnswers {
                onFirstIndex(secondArg())
            }
            coEvery { indexAllWorkspaceSources(secondUris, any()) } coAnswers {
                secondArg<(Int, Int) -> Unit>()(secondUris.size, secondUris.size)
            }
        }
    }

    private fun recordingStatus(
        run: String,
        statuses: CopyOnWriteArrayList<RecordedStatus>,
        onQuiescent: () -> Unit = {},
    ): StatusUpdateCallback = { health, quiescent, message, indexed, total, _, _ ->
        statuses += RecordedStatus(run, health, quiescent, message, indexed, total)
        if (quiescent) onQuiescent()
    }

    @Test
    fun `cancelling indexing ends the progress and propagates the cancellation`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val progress = CopyOnWriteArrayList<ProgressParams>()
        val ended = CountDownLatch(1)
        val client = mockk<LanguageClient>(relaxed = true) {
            every { createProgress(any()) } returns CompletableFuture.completedFuture(null)
            every { notifyProgress(any()) } answers {
                val params = firstArg<ProgressParams>()
                progress += params
                if (params.value.left is WorkDoneProgressEnd) ended.countDown()
            }
        }
        val indexing = CompletableDeferred<Job>()
        val compilation = mockk<GroovyCompilationService> {
            val manager = mockk<WorkspaceManager> {
                every { getWorkspaceSourceUris() } returns listOf(URI.create("file:///w/A.groovy"))
            }
            every { workspaceManager } returns manager
            coEvery { indexAllWorkspaceSources(any(), any()) } coAnswers {
                indexing.complete(checkNotNull(currentCoroutineContext()[Job]))
                awaitCancellation()
            }
        }
        val indexer = WorkspaceIndexer(compilation, scope, Dispatchers.Default, StartupPhaseRecorder())

        indexer.startIndexing(
            client,
            { _, _, _, _, _, _, _ -> },
            emptyList(),
            ServerConfiguration(),
            supportsWorkDoneProgress = true,
        )
        val job = runBlocking { withTimeout(WAIT_MILLIS) { indexing.await() } }
        scope.cancel()

        assertTrue(ended.await(WAIT_MILLIS, TimeUnit.MILLISECONDS), "the progress was left open: $progress")
        runBlocking { withTimeout(WAIT_MILLIS) { job.join() } }
        assertTrue(job.isCancelled, "indexing must end cancelled, not completed")
    }

    private fun trackingProgressClient(
        begunTokens: CopyOnWriteArrayList<String>,
        endedTokens: CopyOnWriteArrayList<String>,
        firstRunEnded: CountDownLatch,
    ): LanguageClient = mockk(relaxed = true) {
        every { createProgress(any()) } returns CompletableFuture.completedFuture(null)
        every { notifyProgress(any()) } answers {
            val params = firstArg<ProgressParams>()
            val token = params.token.left
            when (params.value.left) {
                is WorkDoneProgressBegin -> begunTokens += token
                is WorkDoneProgressEnd -> {
                    endedTokens += token
                    if (begunTokens.firstOrNull() == token) firstRunEnded.countDown()
                }
            }
        }
    }

    @Test
    fun `starting a second indexing run cancels the first run and ends its progress`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val begunTokens = CopyOnWriteArrayList<String>()
            val endedTokens = CopyOnWriteArrayList<String>()
            val firstRunEnded = CountDownLatch(1)
            val secondRunReady = CountDownLatch(1)
            val client = trackingProgressClient(begunTokens, endedTokens, firstRunEnded)
            val firstJob = CompletableDeferred<Job>()
            val compilation = twoRunCompilation(
                firstUris = listOf(URI.create("file:///w/First.groovy")),
                secondUris = listOf(URI.create("file:///w/SecondA.groovy"), URI.create("file:///w/SecondB.groovy")),
            ) {
                firstJob.complete(checkNotNull(currentCoroutineContext()[Job]))
                awaitCancellation()
            }
            val indexer = WorkspaceIndexer(compilation, scope, Dispatchers.Default, StartupPhaseRecorder())
            val statuses = CopyOnWriteArrayList<RecordedStatus>()

            indexer.startIndexing(
                client,
                recordingStatus("first", statuses),
                emptyList(),
                ServerConfiguration(),
                supportsWorkDoneProgress = true,
            )
            val job1 = runBlocking { withTimeout(WAIT_MILLIS) { firstJob.await() } }

            indexer.startIndexing(
                client,
                recordingStatus("second", statuses) { secondRunReady.countDown() },
                emptyList(),
                ServerConfiguration(),
                supportsWorkDoneProgress = true,
            )

            assertTrue(firstRunEnded.await(WAIT_MILLIS, TimeUnit.MILLISECONDS), "first run progress should end")
            runBlocking { withTimeout(WAIT_MILLIS) { job1.join() } }
            assertTrue(job1.isCancelled, "superseded indexing run must be cancelled")
            assertTrue(secondRunReady.await(WAIT_MILLIS, TimeUnit.MILLISECONDS), "second run should reach Ready")

            assertTrue(
                statuses.any {
                    it.run == "second" && it.quiescent && it.message == "Ready" && it.filesTotal == 2
                },
            )
            assertFalse(
                statuses.any { it.run == "first" && it.quiescent },
                "superseded run must never report a terminal status: $statuses",
            )
            assertTrue(
                begunTokens.first() in endedTokens,
                "first run progress token must be closed: begun=$begunTokens ended=$endedTokens",
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `superseded indexing run cannot leak stale progress or completion status`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val firstEntered = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val firstFinished = CompletableDeferred<Unit>()
            val secondReady = CountDownLatch(1)
            val compilation = twoRunCompilation(
                firstUris = listOf(URI.create("file:///w/Old.groovy")),
                secondUris = listOf(URI.create("file:///w/NewA.groovy"), URI.create("file:///w/NewB.groovy")),
            ) { progressCallback ->
                firstEntered.complete(Unit)
                // Simulate work that ignores cancellation until a late callback and return occur.
                withContext(NonCancellable) {
                    releaseFirst.await()
                    progressCallback(1, 1)
                }
                firstFinished.complete(Unit)
            }
            val indexer = WorkspaceIndexer(compilation, scope, Dispatchers.Default, StartupPhaseRecorder())
            val statuses = CopyOnWriteArrayList<RecordedStatus>()

            indexer.startIndexing(null, recordingStatus("first", statuses), emptyList(), ServerConfiguration())
            runBlocking { withTimeout(WAIT_MILLIS) { firstEntered.await() } }

            val statusesBeforeSecond = statuses.size
            indexer.startIndexing(
                null,
                recordingStatus("second", statuses) { secondReady.countDown() },
                emptyList(),
                ServerConfiguration(),
            )
            assertTrue(secondReady.await(WAIT_MILLIS, TimeUnit.MILLISECONDS), "second run should complete")

            releaseFirst.complete(Unit)
            runBlocking { withTimeout(WAIT_MILLIS) { firstFinished.await() } }

            val statusesAfterSecondStarted = statuses.drop(statusesBeforeSecond)
            assertTrue(
                statusesAfterSecondStarted.all { it.run == "second" },
                "no stale status from first run may leak after second run starts: $statusesAfterSecondStarted",
            )
            assertEquals("Ready", statusesAfterSecondStarted.last().message)
            assertEquals(2, statusesAfterSecondStarted.last().filesTotal)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cancel stops active indexing job and suppresses late failure status`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val entered = CompletableDeferred<Job>()
            val release = CompletableDeferred<Unit>()
            val compilation = mockk<GroovyCompilationService> {
                val manager = mockk<WorkspaceManager> {
                    every { getWorkspaceSourceUris() } returns listOf(URI.create("file:///w/A.groovy"))
                }
                every { workspaceManager } returns manager
                coEvery { indexAllWorkspaceSources(any(), any()) } coAnswers {
                    val progressCallback = secondArg<(Int, Int) -> Unit>()
                    entered.complete(checkNotNull(currentCoroutineContext()[Job]))
                    withContext(NonCancellable) {
                        release.await()
                        progressCallback(1, 1)
                    }
                    error("late failure after cancel")
                }
            }
            val indexer = WorkspaceIndexer(compilation, scope, Dispatchers.Default, StartupPhaseRecorder())
            val statuses = CopyOnWriteArrayList<RecordedStatus>()

            indexer.startIndexing(null, recordingStatus("cancelled", statuses), emptyList(), ServerConfiguration())
            val job = runBlocking { withTimeout(WAIT_MILLIS) { entered.await() } }
            val statusesBeforeCancel = statuses.size

            indexer.cancel()
            release.complete(Unit)
            runBlocking { withTimeout(WAIT_MILLIS) { job.join() } }

            assertTrue(job.isCancelled, "explicit cancel must cancel active indexing job")
            assertEquals(
                statusesBeforeCancel,
                statuses.size,
                "cancelled run must not emit late progress or failure status: $statuses",
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `starting on an already cancelled scope closes progress and leaves no active job`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.cancel()
        val begunTokens = CopyOnWriteArrayList<String>()
        val endedTokens = CopyOnWriteArrayList<String>()
        val ended = CountDownLatch(1)
        val client = trackingProgressClient(begunTokens, endedTokens, ended)
        val compilation = mockk<GroovyCompilationService> {
            val manager = mockk<WorkspaceManager> {
                every { getWorkspaceSourceUris() } returns listOf(URI.create("file:///w/A.groovy"))
            }
            every { workspaceManager } returns manager
        }
        val indexer = WorkspaceIndexer(compilation, scope, Dispatchers.Default, StartupPhaseRecorder())

        indexer.startIndexing(
            client,
            { _, _, _, _, _, _, _ -> },
            emptyList(),
            ServerConfiguration(),
            supportsWorkDoneProgress = true,
        )

        assertTrue(ended.await(WAIT_MILLIS, TimeUnit.MILLISECONDS), "progress must close on cancelled scope")
        assertEquals(begunTokens.toList(), endedTokens.toList())
        assertFalse(indexer.hasActiveRun, "already completed job must not stay installed as activeJob")
    }

    @Test
    fun `cancelling before coroutine body enters still closes progress cleanly`() {
        val dispatcher = StandardTestDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val begunTokens = CopyOnWriteArrayList<String>()
            val endedTokens = CopyOnWriteArrayList<String>()
            val ended = CountDownLatch(1)
            val client = trackingProgressClient(begunTokens, endedTokens, ended)
            val compilation = mockk<GroovyCompilationService> {
                val manager = mockk<WorkspaceManager> {
                    every { getWorkspaceSourceUris() } returns listOf(URI.create("file:///w/A.groovy"))
                }
                every { workspaceManager } returns manager
                coEvery { indexAllWorkspaceSources(any(), any()) } returns Unit
            }
            val indexer = WorkspaceIndexer(compilation, scope, dispatcher, StartupPhaseRecorder())

            indexer.startIndexing(
                client,
                { _, _, _, _, _, _, _ -> },
                emptyList(),
                ServerConfiguration(),
                supportsWorkDoneProgress = true,
            )
            indexer.cancel()
            dispatcher.scheduler.runCurrent()

            assertTrue(ended.await(WAIT_MILLIS, TimeUnit.MILLISECONDS), "progress must close on pre-entry cancel")
            assertEquals(begunTokens.toList(), endedTokens.toList())
            assertFalse(indexer.hasActiveRun)
            coVerify(exactly = 0) { compilation.indexAllWorkspaceSources(any(), any()) }
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        const val WAIT_MILLIS = 10_000L
    }
}
