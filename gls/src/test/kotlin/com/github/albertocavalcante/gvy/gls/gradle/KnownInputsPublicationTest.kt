// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.gradle

import com.github.albertocavalcante.gvy.build.BuildInputFence
import com.github.albertocavalcante.gvy.build.BuildTool
import com.github.albertocavalcante.gvy.build.BuildToolFileWatcher
import com.github.albertocavalcante.gvy.build.BuildToolManager
import com.github.albertocavalcante.gvy.build.ExecutionAuthoritySource
import com.github.albertocavalcante.gvy.build.KnownBuildInputs
import com.github.albertocavalcante.gvy.build.WorkspaceResolution
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KnownInputsPublicationTest {
    @Test
    fun `reset fences a model input update already waiting outside manager lock`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val installed = AtomicBoolean(true)
        val watcher = object : BuildToolFileWatcher {
            override fun startWatching(projectDir: Path) = Unit
            override fun stopWatching() = Unit
            override fun isWatching() = true
            override fun updateKnownInputs(inputs: KnownBuildInputs, fence: BuildInputFence, generation: Long) {
                entered.countDown()
                check(release.await(30, TimeUnit.SECONDS))
                installed.set(fence.install(generation, inputs))
                finished.countDown()
            }
        }
        val tool = mockk<BuildTool>()
        every { tool.name } returns "Gradle"
        every { tool.createWatcher(any(), any()) } returns watcher
        every { tool.resolve(any(), any(), any()) } returns WorkspaceResolution(
            emptyList(),
            emptyList(),
            knownBuildInputs = KnownBuildInputs(listOf(Path.of("/workspace/nested")), emptyList()),
        )
        val tools = mockk<BuildToolManager>()
        every { tools.detectBuildTool(any()) } returns tool
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = DependencyManager(tools, scope, ExecutionAuthoritySource.GRANTED)
        try {
            manager.startAsyncResolution(Path.of("/workspace"), ResolutionCallbacks(onComplete = {}))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            manager.reset()
            release.countDown()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            assertFalse(installed.get())
        } finally {
            release.countDown()
            manager.cancel()
            scope.cancel()
        }
    }

    @Test
    fun `a watcher failure while updating inputs keeps the model usable`(): Unit = runBlocking {
        val watcher = object : BuildToolFileWatcher {
            override fun startWatching(projectDir: Path) = Unit
            override fun stopWatching() = Unit
            override fun isWatching() = true
            override fun updateKnownInputs(inputs: KnownBuildInputs, fence: BuildInputFence, generation: Long) {
                error("watch service closed")
            }
        }
        val resolution = WorkspaceResolution(
            emptyList(),
            emptyList(),
            knownBuildInputs = KnownBuildInputs(listOf(Path.of("/workspace/nested")), emptyList()),
        )
        val tool = mockk<BuildTool>()
        every { tool.name } returns "Gradle"
        every { tool.createWatcher(any(), any()) } returns watcher
        every { tool.resolve(any(), any(), any()) } returns resolution
        val tools = mockk<BuildToolManager>()
        every { tools.detectBuildTool(any()) } returns tool
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = DependencyManager(tools, scope, ExecutionAuthoritySource.GRANTED)
        val completed = CompletableDeferred<WorkspaceResolution>()
        try {
            manager.startAsyncResolution(
                Path.of("/workspace"),
                ResolutionCallbacks(onComplete = { completed.complete(it) }, onError = { throw it }),
            )

            assertEquals(resolution, withTimeout(5_000) { completed.await() })
            // The terminal state may be published after onComplete returns.
            withTimeout(5_000) { while (manager.getState() != DependencyManager.State.COMPLETED) yield() }
        } finally {
            manager.cancel()
            scope.cancel()
        }
    }
}
