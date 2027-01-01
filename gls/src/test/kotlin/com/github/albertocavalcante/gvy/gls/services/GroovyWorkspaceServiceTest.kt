// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.gls.Version
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.ServerCapabilitiesFactory
import com.github.albertocavalcante.gvy.gls.test.parseGroovyVersion
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionRange
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionResolver
import com.github.albertocavalcante.gvy.gls.worker.WorkerCapabilities
import com.github.albertocavalcante.gvy.gls.worker.WorkerConnector
import com.github.albertocavalcante.gvy.gls.worker.WorkerDescriptor
import com.github.albertocavalcante.gvy.gls.worker.WorkerRouter
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.eclipse.lsp4j.WorkspaceSymbolParams
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor

class GroovyWorkspaceServiceTest {

    private val testScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `blank workspace symbol query returns empty result for an empty workspace`() {
        val compilationService = GroovyCompilationService()
        val service = GroovyWorkspaceService(compilationService, compilationService.symbolIndexingService, testScope)

        val either = service.symbol(WorkspaceSymbolParams("   ")).get()

        assertTrue(either.isLeft)
        assertTrue(either.left.isEmpty())
    }

    @Test
    fun `empty workspace symbol query lists the indexed symbols without imports`() {
        val file = Files.writeString(
            tempDir.resolve("Greeter.groovy"),
            "import java.util.concurrent.TimeUnit\nclass Greeter {\n    def hello() {}\n}\n",
        )
        val compilationService = GroovyCompilationService()
        runBlocking { compilationService.symbolIndexingService.indexFile(file.toUri()) }
        val service = GroovyWorkspaceService(compilationService, compilationService.symbolIndexingService, testScope)

        // SymbolInformation's accessors are deprecated in LSP4J; its rendering lists the name and kind.
        val names = service.symbol(WorkspaceSymbolParams("")).get().left.map { it.toString() }

        assertTrue(names.any { it.contains("Greeter") }, "classes are listed: $names")
        assertTrue(names.any { it.contains("hello") }, "methods are listed: $names")
        assertTrue(names.none { it.contains("TimeUnit") }, "imports are not symbols: $names")
    }

    @Test
    fun `configuration change reselects worker`() {
        val compilationService = GroovyCompilationService()
        val worker = WorkerDescriptor(
            id = "override-worker",
            supportedRange = GroovyVersionRange(parseGroovyVersion("3.0.0"), parseGroovyVersion("4.0.0")),
            capabilities = WorkerCapabilities(),
            connector = WorkerConnector.InProcess,
        )
        val service = GroovyWorkspaceService(
            compilationService = compilationService,
            symbolIndexer = compilationService.symbolIndexingService,
            coroutineScope = testScope,
            workerRouter = WorkerRouter(listOf(worker)),
        )

        val override = DidChangeConfigurationParams(mapOf("groovy.language.version" to "3.0.0"))
        service.didChangeConfiguration(override)
        assertEquals(worker, compilationService.getSelectedWorker())

        // Simulate dependency resolution finishing with the older initialization options.
        val staleVersion = GroovyVersionResolver().resolve(emptyList(), "4.0.0")
        compilationService.updateGroovySelection(staleVersion, null)
        assertEquals(staleVersion, compilationService.getGroovyVersionInfo())
        service.didChangeConfiguration(override)
        assertEquals(worker, compilationService.getSelectedWorker())
        assertEquals(parseGroovyVersion("3.0.0"), compilationService.getGroovyVersionInfo()?.version)
    }

    @Test
    fun `open documents are refreshed only after the new version is selected`() {
        val compilationService = GroovyCompilationService()
        val documents = io.mockk.mockk<GroovyTextDocumentService>(relaxed = true)
        var versionWhenRefreshed: String? = null
        io.mockk.every { documents.updateConfiguration(any()) } answers {
            versionWhenRefreshed = compilationService.getGroovyVersionInfo()?.version?.raw
        }
        val service = GroovyWorkspaceService(
            compilationService,
            compilationService.symbolIndexingService,
            testScope,
            textDocumentService = documents,
        )

        service.didChangeConfiguration(DidChangeConfigurationParams(mapOf("groovy.language.version" to "2.5.0")))

        assertEquals("2.5.0", versionWhenRefreshed)
    }

    @Test
    fun `groovy version command returns server version`() {
        val compilationService = GroovyCompilationService()
        val service = GroovyWorkspaceService(compilationService, compilationService.symbolIndexingService, testScope)

        val result = service.executeCommand(ExecuteCommandParams("groovy.version", emptyList())).get()

        assertEquals(Version.display, result)
    }

    @Test
    fun `unknown command fails with invalid params naming the command`() {
        val compilationService = GroovyCompilationService()
        val service = GroovyWorkspaceService(compilationService, compilationService.symbolIndexingService, testScope)

        val future = service.executeCommand(ExecuteCommandParams("groovy.resolveDependencies", emptyList()))

        assertTrue(future.isCompletedExceptionally)
        val thrown = assertThrows<ExecutionException> { future.get() }
        val cause = assertInstanceOf(ResponseErrorException::class.java, thrown.cause)
        assertEquals(ResponseErrorCode.InvalidParams.value, cause.responseError.code)
        assertTrue(cause.responseError.message.contains("groovy.resolveDependencies"))
    }

    @Test
    fun `advertised execute commands are exactly the implemented ones`() {
        val provider = ServerCapabilitiesFactory.createInitializeResult().capabilities.executeCommandProvider

        assertEquals(listOf("groovy.version"), provider?.commands)
    }

    @Test
    fun `coalesceFileEventBatches collapses normal bursts and splits delete-then-recreate into two passes`() {
        val uriA = "file:///ws/A.groovy"
        val uriB = "file:///ws/B.groovy"
        val uriC = "file:///ws/C.groovy"
        val uriD = "file:///ws/D.groovy"

        val normal = coalesceFileEventBatches(
            listOf(
                FileEvent(uriA, FileChangeType.Changed),
                FileEvent(uriB, FileChangeType.Created),
                FileEvent(uriA, FileChangeType.Changed),
                FileEvent(uriC, FileChangeType.Created),
                FileEvent(uriC, FileChangeType.Deleted),
                FileEvent(uriB, FileChangeType.Changed),
            ),
        )
        assertEquals(
            listOf(
                listOf(
                    FileEvent(uriA, FileChangeType.Changed),
                    FileEvent(uriB, FileChangeType.Created),
                    FileEvent(uriC, FileChangeType.Deleted),
                ),
            ),
            normal,
        )

        val recreated = coalesceFileEventBatches(
            listOf(
                FileEvent(uriA, FileChangeType.Changed),
                FileEvent(uriC, FileChangeType.Deleted),
                FileEvent(uriD, FileChangeType.Deleted),
                FileEvent(uriD, FileChangeType.Created),
            ),
        )
        assertEquals(
            listOf(
                listOf(FileEvent(uriC, FileChangeType.Deleted), FileEvent(uriD, FileChangeType.Deleted)),
                listOf(FileEvent(uriA, FileChangeType.Changed), FileEvent(uriD, FileChangeType.Created)),
            ),
            recreated,
        )
    }

    @Test
    fun `folder delete and recreate burst invalidates and reindexes updated child file`() {
        val src = Files.createDirectories(tempDir.resolve("src"))
        val pkg = Files.createDirectories(src.resolve("pkg"))
        val child = Files.writeString(pkg.resolve("Child.groovy"), "class OldChild {}\n")
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val compilationService = GroovyCompilationService(ioDispatcher = Dispatchers.Unconfined)
        compilationService.updateWorkspaceModel(tempDir, emptyList(), listOf(src))
        runBlocking { compilationService.symbolIndexingService.indexAllWorkspaceSources(listOf(child.toUri())) }
        val queuedTasks = ArrayDeque<Runnable>()
        val reindexed = CompletableDeferred<Unit>()
        val symbolIndexer = spyk(compilationService.symbolIndexingService)
        coEvery { symbolIndexer.indexAllWorkspaceSources(any(), any()) } coAnswers {
            compilationService.symbolIndexingService.indexAllWorkspaceSources(firstArg(), secondArg())
            reindexed.complete(Unit)
        }
        val service = GroovyWorkspaceService(
            compilationService = compilationService,
            symbolIndexer = symbolIndexer,
            coroutineScope = localScope,
            sourceChangeDispatcher = Executor { queuedTasks.addLast(it) }.asCoroutineDispatcher(),
        )
        try {
            Files.writeString(child, "class NewChild {}\n")
            service.didChangeWatchedFiles(
                DidChangeWatchedFilesParams(listOf(FileEvent(pkg.toUri().toString(), FileChangeType.Deleted))),
            )
            service.didChangeWatchedFiles(
                DidChangeWatchedFilesParams(listOf(FileEvent(pkg.toUri().toString(), FileChangeType.Created))),
            )
            while (queuedTasks.isNotEmpty()) queuedTasks.removeFirst().run()
            runBlocking { withTimeout(REINDEX_TIMEOUT_MS) { reindexed.await() } }

            val names = compilationService.symbolIndexingService
                .getSymbolIndex(child.toUri())
                ?.getSymbols(child.toUri())
                ?.map { it.name }
                .orEmpty()
            assertTrue("NewChild" in names, "Updated child class should be reindexed after folder recreate: $names")
            assertFalse("OldChild" in names, "Stale child class should be evicted after folder recreate: $names")
        } finally {
            localScope.cancel()
        }
    }

    @Test
    fun `burst didChangeWatchedFiles notifications coalesce into a single workspace update`() {
        val src = Files.createDirectories(tempDir.resolve("src"))
        val fileA = Files.writeString(src.resolve("A.groovy"), "class A {}\n")
        val fileB = Files.writeString(src.resolve("B.groovy"), "class B {}\n")
        val fileC = Files.writeString(src.resolve("C.groovy"), "class C {}\n")
        val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val compilationService = spyk(GroovyCompilationService(ioDispatcher = Dispatchers.Unconfined))
        compilationService.updateWorkspaceModel(tempDir, emptyList(), listOf(src))
        val queuedTasks = ArrayDeque<Runnable>()
        val service = GroovyWorkspaceService(
            compilationService = compilationService,
            symbolIndexer = compilationService.symbolIndexingService,
            coroutineScope = localScope,
            sourceChangeDispatcher = Executor { queuedTasks.addLast(it) }.asCoroutineDispatcher(),
        )
        try {
            clearMocks(compilationService, answers = false, recordedCalls = true, childMocks = false)
            repeat(5) {
                service.didChangeWatchedFiles(
                    DidChangeWatchedFilesParams(listOf(FileEvent(fileA.toUri().toString(), FileChangeType.Changed))),
                )
            }
            service.didChangeWatchedFiles(
                DidChangeWatchedFilesParams(listOf(FileEvent(fileB.toUri().toString(), FileChangeType.Changed))),
            )
            Files.delete(fileC)
            service.didChangeWatchedFiles(
                DidChangeWatchedFilesParams(listOf(FileEvent(fileC.toUri().toString(), FileChangeType.Deleted))),
            )

            while (queuedTasks.isNotEmpty()) queuedTasks.removeFirst().run()

            verify(exactly = 1) { compilationService.onWorkspaceSourcesChanged(any(), any()) }
            val sources = compilationService.workspaceManager.getWorkspaceSources()
            assertTrue(sources.contains(fileA))
            assertTrue(sources.contains(fileB))
            assertFalse(sources.contains(fileC))
        } finally {
            localScope.cancel()
        }
    }

    @Test
    fun `FileType fromPath matches exact names for CodeNarc and build files`() {
        val codenarcPaths = listOf(
            "codenarc.groovy",
            ".codenarc",
            "codenarc.xml",
            "codenarc.properties",
            "/dir/codenarc.groovy",
            "/dir/.codenarc",
            "C:\\dir\\codenarc.groovy",
            "C:\\dir\\.codenarc",
        )
        codenarcPaths.forEach { path ->
            assertEquals(GroovyWorkspaceService.FileType.CODENARC, GroovyWorkspaceService.FileType.fromPath(path), path)
        }

        val buildPaths = listOf(
            "build.gradle",
            "/dir/build.gradle",
            "C:\\dir\\build.gradle.kts",
            "/dir/settings.gradle",
            "C:\\dir\\settings.gradle.kts",
            "/dir/pom.xml",
            "C:\\dir\\gradle.properties",
        )
        buildPaths.forEach { path ->
            assertEquals(GroovyWorkspaceService.FileType.BUILD, GroovyWorkspaceService.FileType.fromPath(path), path)
        }
    }

    @Test
    fun `FileType fromPath classifies prefixed codenarc groovy as source and rejects partial named matches`() {
        val sourcePaths = listOf(
            "custom_codenarc.groovy",
            "/src/main/groovy/custom_codenarc.groovy",
            "C:\\src\\custom_codenarc.groovy",
            "App.groovy",
            "/dir/App.groovy",
            "C:\\dir\\App.java",
        )
        sourcePaths.forEach { path ->
            assertEquals(GroovyWorkspaceService.FileType.SOURCE, GroovyWorkspaceService.FileType.fromPath(path), path)
        }

        listOf("custom.gdsl", "/dir/custom.gdsl", "C:\\dir\\custom.gdsl").forEach { path ->
            assertEquals(GroovyWorkspaceService.FileType.GDSL, GroovyWorkspaceService.FileType.fromPath(path), path)
        }

        val otherPaths = listOf(
            "my.codenarc",
            "/dir/custom_codenarc.xml",
            "/dir/custom_codenarc.properties",
            "/dir/my_build.gradle",
            "/dir/my_settings.gradle.kts",
            "/dir/backup_pom.xml",
            "/dir/custom_gradle.properties",
            "/dir/",
            "C:\\dir\\",
            "",
        )
        otherPaths.forEach { path ->
            assertEquals(GroovyWorkspaceService.FileType.OTHER, GroovyWorkspaceService.FileType.fromPath(path), path)
        }
    }

    @Test
    fun `didChangeWatchedFiles treats custom_codenarc groovy as source instead of CodeNarc config`() {
        val textDocumentService = mockk<GroovyTextDocumentService>(relaxed = true)
        val compilationService = GroovyCompilationService()
        val service = GroovyWorkspaceService(
            compilationService = compilationService,
            symbolIndexer = compilationService.symbolIndexingService,
            coroutineScope = testScope,
            textDocumentService = textDocumentService,
        )

        val customGroovy = tempDir.resolve("custom_codenarc.groovy")
        service.didChangeWatchedFiles(
            DidChangeWatchedFilesParams(listOf(FileEvent(customGroovy.toUri().toString(), FileChangeType.Changed))),
        )
        verify(exactly = 0) { textDocumentService.reloadCodeNarcRulesets() }

        val codenarcConfig = tempDir.resolve("codenarc.groovy")
        service.didChangeWatchedFiles(
            DidChangeWatchedFilesParams(listOf(FileEvent(codenarcConfig.toUri().toString(), FileChangeType.Changed))),
        )
        verify(exactly = 1) { textDocumentService.reloadCodeNarcRulesets() }
    }

    @Test
    fun `didChangeWatchedFiles reloads CodeNarc when explicitly configured propertiesFile changes`() {
        val src = Files.createDirectories(tempDir.resolve("src"))
        val customProperties = src.resolve("custom_codenarc.properties")
        val customGroovy = src.resolve("custom_codenarc.groovy")
        val textDocumentService = mockk<GroovyTextDocumentService>(relaxed = true)
        val compilationService = GroovyCompilationService()
        compilationService.updateWorkspaceModel(tempDir, emptyList(), listOf(src))
        val service = GroovyWorkspaceService(
            compilationService = compilationService,
            symbolIndexer = compilationService.symbolIndexingService,
            coroutineScope = testScope,
            textDocumentService = textDocumentService,
        )
        service.initializeConfiguration(mapOf("groovy.codenarc.propertiesFile" to "src/custom_codenarc.properties"))

        listOf(FileChangeType.Created, FileChangeType.Changed, FileChangeType.Deleted).forEach { changeType ->
            service.didChangeWatchedFiles(
                DidChangeWatchedFilesParams(listOf(FileEvent(customProperties.toUri().toString(), changeType))),
            )
        }
        verify(exactly = 3) { textDocumentService.reloadCodeNarcRulesets() }
        verify(exactly = 3) { textDocumentService.rerunDiagnosticsOnOpenFiles() }

        // Unrelated Groovy file with a codenarc-like suffix still routes as source, not CodeNarc config.
        service.didChangeWatchedFiles(
            DidChangeWatchedFilesParams(listOf(FileEvent(customGroovy.toUri().toString(), FileChangeType.Changed))),
        )
        verify(exactly = 3) { textDocumentService.reloadCodeNarcRulesets() }

        // Absolute file: URI configuration also matches watched changes.
        val externalProperties = tempDir.resolve("external-rules.properties")
        service.initializeConfiguration(
            mapOf("groovy.codenarc.propertiesFile" to externalProperties.toUri().toString()),
        )
        service.didChangeWatchedFiles(
            DidChangeWatchedFilesParams(
                listOf(FileEvent(externalProperties.toUri().toString(), FileChangeType.Changed)),
            ),
        )
        verify(exactly = 4) { textDocumentService.reloadCodeNarcRulesets() }
        verify(exactly = 4) { textDocumentService.rerunDiagnosticsOnOpenFiles() }
    }

    private companion object {
        const val REINDEX_TIMEOUT_MS = 5_000L
    }
}
