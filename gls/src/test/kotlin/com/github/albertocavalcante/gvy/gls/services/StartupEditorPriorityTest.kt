// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.gls.compilation.ColdIndexGate
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.compilation.WorkspaceCompilationResult
import com.github.albertocavalcante.gvy.gls.compilation.WorkspaceCompiler
import com.github.albertocavalcante.gvy.gls.compilation.WorkspaceManager
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.telemetry.StartupPhaseRecorder
import com.github.albertocavalcante.gvy.gls.worker.EditorCompilations
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class StartupEditorPriorityTest {
    @TempDir
    lateinit var root: Path

    enum class Editor { DOCUMENT, SNAPSHOT, TRANSIENT }

    @ParameterizedTest
    @EnumSource(Editor::class)
    fun `startup waits for an active editor after indexing finishes`(kind: Editor): Unit = runTest {
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target {}")
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val real = GroovyCompilationService(workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    if (request.uri == target.toUri() && request.compilePhase > Phases.CONVERSION) {
                        entered.complete(Unit)
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    return delegate.parse(request)
                }
            }
        })
        val service = spyk(real)
        val workspaceCompiler = mockk<WorkspaceCompiler>()
        val indexed = CompletableDeferred<Unit>()
        try {
            real.updateWorkspaceModel(root, emptyList(), listOf(root))
            coEvery { service.indexAllWorkspaceSources(any(), any()) } coAnswers { indexed.complete(Unit) }
            every { service.getWorkspaceCompiler() } returns workspaceCompiler
            coEvery { workspaceCompiler.compileStartup(any(), any()) } coAnswers {
                secondArg<() -> Unit>()()
                WorkspaceCompilationResult(emptySet(), emptyList(), true)
            }
            val editor = async(Dispatchers.Default) {
                if (kind == Editor.DOCUMENT) {
                    service.compile(target.toUri(), "class Target {}")
                } else if (kind == Editor.SNAPSHOT) {
                    service.acquireSnapshot(target.toUri())
                } else {
                    service.compileTransient(target.toUri(), "class Target {}").compilationUnit.classLoader.close()
                }
                Unit
            }
            withContext(Dispatchers.Default) { withTimeout(10_000) { entered.await() } }
            val indexer =
                WorkspaceIndexer(service, this, StandardTestDispatcher(testScheduler), StartupPhaseRecorder()) {
                    service.awaitActiveEditorCompilations()
                }
            indexer.startIndexing(null, { _, _, _, _, _, _, _ -> }, emptyList(), ServerConfiguration())
            runCurrent()
            assertTrue(indexed.isCompleted, "indexing must complete while editor compilation is active")
            coVerify(exactly = 0) { workspaceCompiler.compileStartup(any(), any()) }
            release.countDown()
            withContext(Dispatchers.Default) { withTimeout(10_000) { editor.await() } }
            runCurrent()
            coVerify(exactly = 1) { workspaceCompiler.compileStartup(any(), any()) }
        } finally {
            release.countDown()
            real.shutdown()
        }
    }

    @Test
    fun `cancelled waiter does not affect editor group and wait is bounded`(): Unit = runTest {
        val editors = EditorCompilations()
        val active = editors.enter()
        val cancelled = async { editors.awaitActive() }
        runCurrent()
        assertFalse(cancelled.isCompleted)
        cancelled.cancelAndJoin()
        val next = async { editors.awaitActive() }
        runCurrent()
        assertFalse(next.isCompleted)
        advanceTimeBy(9_999)
        runCurrent()
        assertFalse(next.isCompleted)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(next.isCompleted)
        active.close()
    }

    @Test
    fun `wait covers only editors active at its start`(): Unit = runTest {
        val editors = EditorCompilations()
        val first = editors.enter()
        val waiting = async { editors.awaitActive() }
        runCurrent()
        val later = editors.enter()
        first.close()
        runCurrent()
        assertTrue(waiting.isCompleted)
        later.close()
    }

    @Test
    fun `disk gate releases before startup waits for editor`(): Unit = runTest {
        val gate = ColdIndexGate()
        val index = gate.arm()
        val editors = EditorCompilations()
        val editor = editors.enter()
        val service = mockk<GroovyCompilationService>()
        val manager = mockk<WorkspaceManager>()
        val compiler = mockk<WorkspaceCompiler>()
        val finishIndex = CompletableDeferred<Unit>()
        every { service.workspaceManager } returns manager
        every { manager.getWorkspaceSourceUris() } returns listOf(URI.create("file:///Target.groovy"))
        every { service.getWorkspaceCompiler() } returns compiler
        coEvery { service.indexAllWorkspaceSources(any(), any()) } coAnswers { finishIndex.await() }
        coEvery { compiler.compileStartup(any(), any()) } coAnswers {
            secondArg<() -> Unit>()()
            WorkspaceCompilationResult(emptySet(), emptyList(), true)
        }
        val indexer = WorkspaceIndexer(
            service,
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            StartupPhaseRecorder(),
        ) { editors.awaitActive() }
        indexer.startIndexing(
            null,
            { _, _, _, _, _, _, _ -> },
            emptyList(),
            ServerConfiguration(),
            WorkspaceIndexer.IndexOptions(coldIndex = index),
        )
        val foreground = async { gate.await(ParseMode.WORKSPACE, 100) { true } }
        runCurrent()
        assertFalse(foreground.isCompleted)
        finishIndex.complete(Unit)
        runCurrent()
        assertTrue(foreground.isCompleted)
        coVerify(exactly = 0) { compiler.compileStartup(any(), any()) }
        editor.close()
        runCurrent()
        coVerify(exactly = 1) { compiler.compileStartup(any(), any()) }
    }
}
