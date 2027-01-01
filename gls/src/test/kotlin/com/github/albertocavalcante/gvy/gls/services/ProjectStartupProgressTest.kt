// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.build.BuildTool
import com.github.albertocavalcante.gvy.build.ExecutionAuthoritySource
import com.github.albertocavalcante.gvy.build.ResolutionCancellation
import com.github.albertocavalcante.gvy.build.WorkspaceResolution
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.compilation.WorkspaceManager
import com.github.albertocavalcante.gvy.gls.project.ProjectStrategyRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.ProgressParams
import org.eclipse.lsp4j.WindowClientCapabilities
import org.eclipse.lsp4j.WorkDoneProgressBegin
import org.eclipse.lsp4j.WorkDoneProgressCreateParams
import org.eclipse.lsp4j.WorkDoneProgressEnd
import org.eclipse.lsp4j.WorkspaceFolder
import org.eclipse.lsp4j.services.LanguageClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Every dependency progress the client is shown begins before resolution starts and ends however it stops. */
class ProjectStartupProgressTest {
    @TempDir
    lateinit var workspaceRoot: Path

    // Records what escapes a coroutine, so a test's Error never reaches the global handlers
    private val escaped = CopyOnWriteArrayList<Throwable>()
    private val scope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> escaped += e })
    private val progress = CopyOnWriteArrayList<ProgressParams>()
    private val created = CopyOnWriteArrayList<WorkDoneProgressCreateParams>()
    private val ended = CountDownLatch(1)
    private val resolutionStarted = CountDownLatch(1)
    private val ready = CountDownLatch(1)

    @Test
    fun `a resolution that finishes before the progress begins still ends it`() {
        val client = client {
            // Resolution already running may finish before the begin is sent, as a resolution with no build tool
            // does: let it finish first.
            if (resolutionStarted.count == 0L) ready.await(WAIT_SECONDS, TimeUnit.SECONDS)
        }
        val startup = startup(buildTools = emptyList())

        try {
            start(startup, client)
            assertTrue(ready.await(WAIT_SECONDS, TimeUnit.SECONDS), "startup never became ready")
        } finally {
            scope.cancel()
        }

        assertBeganAndEnded()
    }

    @Test
    fun `shutting down during resolution ends the progress`() {
        val resolving = CountDownLatch(1)
        val startup = startup(buildTools = listOf(blockingTool(resolving)))

        try {
            start(startup, client())
            assertTrue(resolving.await(WAIT_SECONDS, TimeUnit.SECONDS), "resolution never started")
            startup.shutdown() // cancels the attempt in flight
        } finally {
            scope.cancel()
        }

        assertBeganAndEnded()
    }

    @Test
    fun `cancelling the scope during resolution ends the progress`() {
        val resolving = CountDownLatch(1)
        val startup = startup(buildTools = listOf(blockingTool(resolving)))

        try {
            start(startup, client())
            assertTrue(resolving.await(WAIT_SECONDS, TimeUnit.SECONDS), "resolution never started")
            scope.cancel()

            assertTrue(ended.await(WAIT_SECONDS, TimeUnit.SECONDS), "the progress was left open: ${kinds()}")
        } finally {
            scope.cancel()
        }
        assertBeganAndEnded()
    }

    @Test
    fun `a build tool that throws an error ends the progress once`() {
        val error = NoClassDefFoundError("a class the build tool needs")
        val failing = mockk<BuildTool>(relaxed = true) {
            every { name } returns "Broken"
            every { canHandle(any()) } returns true
            every { createWatcher(any(), any()) } returns null
            every { resolve(any(), any(), any()) } throws error
        }
        val startup = startup(buildTools = listOf(failing))

        try {
            start(startup, client())
            assertTrue(ended.await(WAIT_SECONDS, TimeUnit.SECONDS), "the progress was left open: ${kinds()}")
            val resolution = checkNotNull(scope.coroutineContext[Job]).children.toList()
            runBlocking { withTimeout(WAIT_MILLIS) { resolution.joinAll() } }
        } finally {
            scope.cancel()
        }

        assertBeganAndEnded()
        assertEquals(1, progress.count { it.value.left is WorkDoneProgressEnd }, "ended more than once: ${kinds()}")
        assertEquals(listOf<Throwable>(error), escaped.toList(), "the Error escapes resolution, as in production")
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(booleans = [false, true])
    fun `startup and reimport honor the declared work done progress capability`(workDoneProgress: Boolean?) {
        val startup = startup(buildTools = emptyList())
        val bothReady = CountDownLatch(2)

        try {
            start(startup, client(), workDoneProgress) { bothReady.countDown() }
            assertTrue(ready.await(WAIT_SECONDS, TimeUnit.SECONDS), "initial startup never became ready")
            startup.reimport()
            assertTrue(bothReady.await(WAIT_SECONDS, TimeUnit.SECONDS), "reimport never became ready")
        } finally {
            scope.cancel()
        }

        if (workDoneProgress == true) {
            assertEquals(2, created.size)
            assertEquals(2, progress.count { it.value.left is WorkDoneProgressBegin })
            assertEquals(2, progress.count { it.value.left is WorkDoneProgressEnd })
        } else {
            assertTrue(created.isEmpty(), "unexpected progress creation: $created")
            assertTrue(progress.isEmpty(), "unexpected progress notifications: $progress")
        }
    }

    @Test
    fun `shutdown cancels indexing started by an in-flight resolution completion callback`() {
        val inPublish = CountDownLatch(1)
        val releasePublish = CountDownLatch(1)
        val indexingJob = CompletableDeferred<Job>()
        val sourceUri = workspaceRoot.resolve("A.groovy").toUri()
        val workspace = mockk<WorkspaceManager>(relaxed = true) {
            every { getSourceRoots() } returns emptyList()
            every { getWorkspaceSourceUris() } returns listOf(sourceUri)
        }
        val compilation = mockk<GroovyCompilationService>(relaxed = true) {
            every { workspaceManager } returns workspace
            every { updateWorkspaceModel(any(), any(), any(), any()) } answers {
                inPublish.countDown()
                assertTrue(releasePublish.await(WAIT_SECONDS, TimeUnit.SECONDS), "test should release publish")
            }
            coEvery { indexAllWorkspaceSources(any(), any()) } coAnswers {
                indexingJob.complete(checkNotNull(currentCoroutineContext()[Job]))
                awaitCancellation()
            }
        }
        val immediateTool = mockk<BuildTool>(relaxed = true) {
            every { name } returns "Immediate"
            every { canHandle(any()) } returns true
            every { createWatcher(any(), any()) } returns null
            every { resolve(any(), any(), any()) } returns WorkspaceResolution(emptyList(), listOf(workspaceRoot))
        }
        val startup = ProjectStartupManager(
            compilation,
            listOf(immediateTool),
            scope,
            ProjectStrategyRegistry(),
            indexingDispatcher = Dispatchers.Unconfined,
            authority = ExecutionAuthoritySource.GRANTED,
        )
        val shutdownThread = Thread { startup.shutdown() }
        try {
            start(startup, client())
            assertTrue(inPublish.await(WAIT_SECONDS, TimeUnit.SECONDS), "publishAndIndex should enter")
            shutdownThread.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
            while (shutdownThread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                Thread.onSpinWait()
            }
            assertEquals(Thread.State.BLOCKED, shutdownThread.state, "shutdown should wait on dependency callback lock")
            releasePublish.countDown()
            shutdownThread.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
            assertTrue(!shutdownThread.isAlive, "shutdown should finish after publish drains")
            val job = runBlocking { withTimeout(TimeUnit.SECONDS.toMillis(WAIT_SECONDS)) { indexingJob.await() } }
            runBlocking { withTimeout(TimeUnit.SECONDS.toMillis(WAIT_SECONDS)) { job.join() } }
            assertTrue(job.isCancelled, "indexing launched during drain must be cancelled by shutdown")
        } finally {
            releasePublish.countDown()
            scope.cancel()
        }
    }

    private fun start(
        startup: ProjectStartupManager,
        client: LanguageClient,
        workDoneProgress: Boolean? = true,
        onReady: () -> Unit = {},
    ) {
        val clientCapabilities = ClientCapabilities()
        if (workDoneProgress != null) {
            clientCapabilities.window = WindowClientCapabilities().apply { this.workDoneProgress = workDoneProgress }
        }
        val params = InitializeParams().apply {
            workspaceFolders = listOf(WorkspaceFolder(workspaceRoot.toUri().toString(), "ws"))
            capabilities = clientCapabilities
        }
        startup.startAsyncDependencyResolution(client, params, null, {}) { _, quiescent, message, _, _, _, _ ->
            if (message == RESOLUTION_STARTED) resolutionStarted.countDown()
            if (quiescent) {
                ready.countDown()
                onReady()
            }
        }
    }

    /** Records every progress notification; [beforeBegin] may hold the begin back. */
    private fun client(beforeBegin: () -> Unit = {}): LanguageClient = mockk(relaxed = true) {
        every { createProgress(any()) } answers {
            created += firstArg<WorkDoneProgressCreateParams>()
            beforeBegin()
            CompletableFuture.completedFuture(null)
        }
        every { notifyProgress(any()) } answers {
            val params = firstArg<ProgressParams>()
            progress += params
            if (params.value.left is WorkDoneProgressEnd) ended.countDown()
        }
    }

    private fun startup(buildTools: List<BuildTool>): ProjectStartupManager {
        val workspace = mockk<WorkspaceManager>(relaxed = true) {
            every { getSourceRoots() } returns emptyList()
            every { getWorkspaceSourceUris() } returns emptyList()
        }
        val compilation = mockk<GroovyCompilationService>(relaxed = true) {
            every { workspaceManager } returns workspace
        }
        return ProjectStartupManager(
            compilation,
            buildTools,
            scope,
            ProjectStrategyRegistry(),
            authority = ExecutionAuthoritySource.GRANTED,
        )
    }

    /** A build tool for any workspace whose resolution runs until it is cancelled. */
    private fun blockingTool(resolving: CountDownLatch): BuildTool = mockk(relaxed = true) {
        every { name } returns "Blocking"
        every { canHandle(any()) } returns true
        every { createWatcher(any(), any()) } returns null
        every { resolve(any(), any(), any()) } answers {
            val cancellation = thirdArg<ResolutionCancellation>()
            val stopped = CountDownLatch(1)
            cancellation.onCancel { stopped.countDown() }.use {
                resolving.countDown()
                check(stopped.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the resolution was never cancelled" }
            }
            cancellation.throwIfCancelled()
            WorkspaceResolution(emptyList(), emptyList())
        }
    }

    private fun kinds(): List<String?> = progress.map { it.value.left?.javaClass?.simpleName }

    private fun assertBeganAndEnded() {
        val values = progress.map { it.value.left }
        assertIs<WorkDoneProgressBegin>(values.firstOrNull(), "the progress must begin first: ${kinds()}")
        assertIs<WorkDoneProgressEnd>(values.lastOrNull(), "the progress was left open: ${kinds()}")
    }

    private companion object {
        const val WAIT_SECONDS = 10L
        const val WAIT_MILLIS = 10_000L
        const val RESOLUTION_STARTED = "Starting dependency resolution..."
    }
}
