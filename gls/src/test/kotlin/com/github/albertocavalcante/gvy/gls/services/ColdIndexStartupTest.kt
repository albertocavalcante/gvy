// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.gls.compilation.ColdIndexGate
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.compilation.MAX_INTERACTIVE_SOURCES
import com.github.albertocavalcante.gvy.gls.compilation.WorkspaceCompilationResult
import com.github.albertocavalcante.gvy.gls.compilation.WorkspaceCompiler
import com.github.albertocavalcante.gvy.gls.compilation.WorkspaceManager
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.config.StartupBudget
import com.github.albertocavalcante.gvy.gls.telemetry.StartupPhaseRecorder
import com.github.albertocavalcante.nativeapi.ParseMode
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ColdIndexStartupTest {
    @Test
    fun `index completion releases foreground before semantic workspace compilation ends`(): Unit = runTest {
        val gate = ColdIndexGate()
        val index = gate.arm()
        val indexed = CompletableDeferred<Unit>()
        val compile = CompletableDeferred<Unit>()
        val service = mockk<GroovyCompilationService>()
        val manager = mockk<WorkspaceManager>()
        val compiler = mockk<WorkspaceCompiler>()
        every { service.workspaceManager } returns manager
        every { manager.getWorkspaceSourceUris() } returns (1..100).map { URI.create("file:///w/F$it.groovy") }
        every { service.getWorkspaceCompiler() } returns compiler
        coEvery { service.indexAllWorkspaceSources(any(), any()) } coAnswers { indexed.await() }
        coEvery { compiler.compileStartup(StartupBudget(500), any()) } coAnswers {
            secondArg<() -> Unit>()()
            compile.await()
            WorkspaceCompilationResult(emptySet(), emptyList(), true)
        }
        val indexer =
            WorkspaceIndexer(service, backgroundScope, StandardTestDispatcher(testScheduler), StartupPhaseRecorder())
        indexer.startIndexing(null, { _, _, _, _, _, _, _ ->
        }, emptyList(), ServerConfiguration(), WorkspaceIndexer.IndexOptions(coldIndex = index))
        val foreground = async { gate.await(ParseMode.WORKSPACE, 100, missing = { 100 }) }
        runCurrent()
        assertFalse(foreground.isCompleted)

        indexed.complete(Unit)
        runCurrent()
        assertTrue(foreground.isCompleted)
        coVerify(exactly = 1) { compiler.compileStartup(StartupBudget(500), any()) }
        assertFalse(compile.isCompleted)
        compile.complete(Unit)
        runCurrent()
    }

    @Test
    fun `large workspaces refresh early diagnostics after disk declarations become available`(): Unit = runTest {
        val indexed = CompletableDeferred<Unit>()
        val service = mockk<GroovyCompilationService>()
        val manager = mockk<WorkspaceManager>()
        every { service.workspaceManager } returns manager
        every { manager.getWorkspaceSourceUris() } returns
            (0..MAX_INTERACTIVE_SOURCES).map { URI.create("file:///w/F$it.groovy") }
        coEvery { service.indexAllWorkspaceSources(any(), any()) } coAnswers { indexed.await() }
        val indexer =
            WorkspaceIndexer(service, backgroundScope, StandardTestDispatcher(testScheduler), StartupPhaseRecorder())
        var refreshed = false
        val options = WorkspaceIndexer.IndexOptions(refreshOpenDocuments = { refreshed = true })
        indexer.startIndexing(null, { _, _, _, _, _, _, _ ->
        }, emptyList(), ServerConfiguration(maxWorkspaceFiles = 1), options)
        runCurrent()
        assertFalse(refreshed)
        indexed.complete(Unit)
        runCurrent()
        assertTrue(refreshed)
    }

    @Test
    fun `failed index releases waiting foreground`(): Unit = runTest {
        val gate = ColdIndexGate()
        val index = gate.arm()
        val service = mockk<GroovyCompilationService>()
        val manager = mockk<WorkspaceManager>()
        val entered = CompletableDeferred<Unit>()
        every { service.workspaceManager } returns manager
        every { manager.getWorkspaceSourceUris() } returns (1..100).map { URI.create("file:///w/F$it.groovy") }
        coEvery { service.indexAllWorkspaceSources(any(), any()) } coAnswers {
            entered.await()
            error("index failed")
        }
        val indexer =
            WorkspaceIndexer(service, backgroundScope, StandardTestDispatcher(testScheduler), StartupPhaseRecorder())
        indexer.startIndexing(null, { _, _, _, _, _, _, _ ->
        }, emptyList(), ServerConfiguration(), WorkspaceIndexer.IndexOptions(coldIndex = index))
        val foreground = async { gate.await(ParseMode.WORKSPACE, 100, missing = { 100 }) }
        runCurrent()
        assertFalse(foreground.isCompleted)
        entered.complete(Unit)
        runCurrent()
        assertTrue(foreground.isCompleted)
    }
}
