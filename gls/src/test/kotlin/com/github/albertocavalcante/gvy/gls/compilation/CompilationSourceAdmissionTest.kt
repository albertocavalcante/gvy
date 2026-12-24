package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.sources.ExternalSourceRegistry
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompilationSourceAdmissionTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `retargeted secondary roots files buffers and class-locator results are excluded before parsing`(): Unit = runBlocking {
        assumeTrue(!System.getProperty("os.name").startsWith("Windows"), "Symlink privileges are not assumed")
        val ordinary = Files.createDirectory(root.resolve("ordinary"))
        val managed = Files.createDirectory(root.resolve("managed"))
        val sources = Files.createDirectory(root.resolve("src"))
        Files.writeString(ordinary.resolve("Mode.groovy"), "package p\nclass Mode {}")
        Files.writeString(managed.resolve("Mode.groovy"), "package p\nclass Mode {}")
        val alias = Files.createSymbolicLink(root.resolve("dependency"), ordinary)
        val selected = alias.resolve("Mode.groovy").toUri()
        val uri = sources.resolve("Money.groovy").toUri()
        val unsaved = sources.resolve("Unsaved.groovy").toUri()
        val documents = DocumentProvider().apply {
            put(selected, "package p\nclass Mode {}", 1)
            put(unsaved, "class Unsaved {}", 1)
        }
        val registry = ExternalSourceRegistry(root.resolve("views"), managedRoots = listOf(managed))
        val manager = WorkspaceManager(sourceExclusion = { registry.isManaged(it.toUri()) })
        manager.updateWorkspaceModel(root, emptyList(), listOf(alias, sources))
        val requests = mutableListOf<ParseRequest>()
        val located = mutableListOf<Path>()
        val compilation = GroovyCompilationService(
            documentProvider = documents,
            workspaceManager = manager,
            workerSessionDecorator = { delegate -> object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    requests.add(request)
                    located.addAll(request.workspaceClassLocator?.invoke("p.Mode").orEmpty())
                    return delegate.parse(request)
                }
            } },
        )
        try {
            assertTrue(compilation.compile(selected, "package p\nclass Mode {}").isSuccess)
            assertNotNull(compilation.symbolIndexingService.findClasses(ClassNameQuery.Exact("Mode")).singleOrNull())
            Files.delete(alias)
            Files.createSymbolicLink(alias, managed)
            requests.clear()
            located.clear()

            assertTrue(compilation.compile(uri, "class Money {}").isSuccess)
            compilation.compileTransient(uri, "class Money { String currency }")
            val disk = sources.resolve("Disk.groovy")
            Files.writeString(disk, "class Disk {}")
            assertNotNull(compilation.ensureCompiled(disk.toUri()))
            compilation.symbolIndexingService.invalidate(disk.toUri())
            assertNotNull(compilation.symbolIndexingService.indexFile(disk.toUri()))

            assertTrue(requests.size >= 4, "Normal, transient, minimal and indexing paths must all reach the admitted worker")
            assertTrue(requests.all { alias !in it.sourceRoots && selected !in it.openSources })
            assertTrue(requests.all { request -> request.workspaceSources.none { it.startsWith(alias) } })
            assertTrue(requests.filter { it.uri == uri }.all { unsaved in it.openSources }, "Ordinary unsaved files remain inputs")
            assertTrue(located.isEmpty(), "An old indexed URI cannot reintroduce the retargeted managed class")
            assertNotNull(compilation.captureSourceRequest(uri, "java.lang.String"), "Filtered native roots still form a usable ordinary source context")
        } finally {
            compilation.shutdown()
        }
    }

    @Test
    fun `closed cached documents recompile without a secondary alias that became managed`(): Unit = runBlocking {
        assumeTrue(!System.getProperty("os.name").startsWith("Windows"), "Symlink privileges are not assumed")
        val ordinary = Files.createDirectory(root.resolve("ordinary"))
        val managed = Files.createDirectory(root.resolve("managed"))
        val sources = Files.createDirectory(root.resolve("src"))
        Files.writeString(ordinary.resolve("Mode.groovy"), "package p\nclass Mode {}")
        Files.writeString(managed.resolve("Mode.groovy"), "package p\nclass Mode {}")
        val alias = Files.createSymbolicLink(root.resolve("dependency"), ordinary)
        val primary = Files.writeString(sources.resolve("Money.groovy"), "class Money {}")
        val uri = primary.toUri()
        val secondary = alias.resolve("Mode.groovy").toUri()
        val documents = DocumentProvider().apply { put(secondary, "package p\nclass Mode {}", 1) }
        val registry = ExternalSourceRegistry(root.resolve("views"), managedRoots = listOf(managed))
        val manager = WorkspaceManager(sourceExclusion = { registry.isManaged(it.toUri()) })
        manager.updateWorkspaceModel(root, emptyList(), listOf(alias, sources))
        val requests = mutableListOf<ParseRequest>()
        val compilation = GroovyCompilationService(
            documentProvider = documents,
            workspaceManager = manager,
            workerSessionDecorator = { delegate -> object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    requests.add(request)
                    return delegate.parse(request)
                }
            } },
        )
        try {
            assertTrue(compilation.compile(uri, "class Money {}").isSuccess)
            val original = assertNotNull(compilation.getCompiledSnapshot(uri)).parseResult
            val before = requests.size
            assertNotNull(compilation.ensureCompiled(uri))
            assertEquals(before, requests.size, "An unchanged ordinary closed document still uses its cached unit")
            Files.delete(alias)
            Files.createSymbolicLink(alias, managed)

            assertNotNull(compilation.ensureCompiled(uri))

            assertTrue(requests.size > before, "Closed-file cache replay must not bypass secondary input admission")
            assertNotSame(original, assertNotNull(compilation.getCompiledSnapshot(uri)).parseResult)
            assertTrue(requests.drop(before).all { alias !in it.sourceRoots && secondary !in it.openSources })
            assertTrue(requests.drop(before).all { request -> request.workspaceSources.none { it.startsWith(alias) } })
        } finally {
            compilation.shutdown()
        }
    }

    @Test
    fun `an ordinary open alias retargeted into managed sources is never parsed or replayed as a workspace document`(): Unit = runBlocking {
        assumeTrue(!System.getProperty("os.name").startsWith("Windows"), "Symlink privileges are not assumed")
        val ordinary = Files.createDirectory(root.resolve("ordinary"))
        val managed = Files.createDirectory(root.resolve("managed"))
        Files.writeString(ordinary.resolve("Money.groovy"), "class Money {}")
        Files.writeString(managed.resolve("Money.groovy"), "class Money {}")
        val alias = Files.createSymbolicLink(root.resolve("document"), ordinary)
        val uri = alias.resolve("Money.groovy").toUri()
        val documents = DocumentProvider().apply { put(uri, "class Money {}", 1) }
        val registry = ExternalSourceRegistry(root.resolve("views"), managedRoots = listOf(managed))
        var parses = 0
        val compilation = GroovyCompilationService(
            documentProvider = documents,
            workspaceManager = WorkspaceManager(sourceExclusion = { registry.isManaged(it.toUri()) }),
            workerSessionDecorator = { delegate -> object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    parses++
                    return delegate.parse(request)
                }
            } },
        )
        try {
            assertTrue(compilation.compile(uri, "class Money {}").isSuccess)
            val before = parses
            Files.delete(alias)
            Files.createSymbolicLink(alias, managed)

            assertFalse(compilation.compile(uri, "class Money {}").isSuccess, "A cached result cannot admit a now-managed document")
            assertNull(compilation.ensureCompiled(uri))
            assertNull(compilation.captureSourceRequest(uri, "java.lang.String"))
            assertEquals(before, parses, "Admission must happen before compiler transforms or secondary source loading")
        } finally {
            compilation.shutdown()
        }
    }
}
