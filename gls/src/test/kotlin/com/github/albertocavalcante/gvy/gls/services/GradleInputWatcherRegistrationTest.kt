// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.build.gradle.GradleBuildFileWatcher
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.project.ProjectStrategyRegistry
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.DidChangeWatchedFilesCapabilities
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidChangeWatchedFilesRegistrationOptions
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.eclipse.lsp4j.RegistrationParams
import org.eclipse.lsp4j.WorkspaceClientCapabilities
import org.eclipse.lsp4j.services.LanguageClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GradleInputWatcherRegistrationTest {
    @TempDir lateinit var tempDir: Path

    @Test
    fun `registered LSP patterns forward selected inputs even without a native watcher`() {
        val registrations = mutableListOf<RegistrationParams>()
        val client = mockk<LanguageClient>()
        every { client.registerCapability(any()) } answers {
            registrations.add(firstArg())
            CompletableFuture.completedFuture(null)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val compilation = GroovyCompilationService()
        val startup = ProjectStartupManager(compilation, emptyList(), scope, ProjectStrategyRegistry())
        val capabilities = ClientCapabilities().apply {
            workspace = WorkspaceClientCapabilities().apply {
                didChangeWatchedFiles = DidChangeWatchedFilesCapabilities(true)
            }
        }
        val missingRoot = tempDir.resolve("missing")
        val changed = CountDownLatch(1)
        val watcher = GradleBuildFileWatcher(scope, { changed.countDown() }, debounceDelayMs = 0)
        try {
            startup.registerFileWatchers(client, capabilities)
            val registration = registrations.flatMap { it.registrations }
                .single { it.id == "groovy-lsp-file-watchers" }
            val options = registration.registerOptions as DidChangeWatchedFilesRegistrationOptions
            val patterns = options.watchers.map { it.globPattern.left }.toSet()
            assertTrue("**/gradle/libs.versions.toml" in patterns)
            assertTrue("**/gradle/wrapper/gradle-wrapper.properties" in patterns)
            assertTrue("**/*.gradle.kts" in patterns)

            watcher.startWatching(missingRoot)
            assertFalse(watcher.isWatching())
            val workspace = GroovyWorkspaceService(
                compilation,
                compilation.symbolIndexingService,
                scope,
                onBuildFilesChanged = { paths -> paths.forEach(watcher::onFileChanged) },
            )
            fun notify(path: Path) = workspace.didChangeWatchedFiles(
                DidChangeWatchedFilesParams(listOf(FileEvent(path.toUri().toString(), FileChangeType.Changed))),
            )
            notify(missingRoot.resolve("src/Main.groovy"))
            assertFalse(changed.await(150, TimeUnit.MILLISECONDS))
            notify(missingRoot.resolve("gradle/libs.versions.toml"))
            assertTrue(changed.await(5, TimeUnit.SECONDS))
            assertEquals(0L, changed.count)
        } finally {
            watcher.stopWatching()
            scope.cancel()
            compilation.shutdown()
        }
    }
}
