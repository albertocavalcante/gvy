// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.codehaus.groovy.ast.ModuleNode
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.createFile
import kotlin.io.path.writeText
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SymbolIndexingServiceTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var indexingService: SymbolIndexingService
    private lateinit var workerSessionManager: WorkerSessionManager
    private lateinit var workspaceManager: WorkspaceManager
    private val testDispatcher = UnconfinedTestDispatcher()
    private val ownership = ArtifactOwnership()

    @BeforeTest
    fun setup() {
        workerSessionManager = mockk(relaxed = true)
        workerSessionManager.delegateCapturedSessionToParseStub()
        workspaceManager = mockk(relaxed = true)

        // Default mocking for workspace manager
        // Disk indexing reads one workspace model (#1278)
        every { workspaceManager.current() } returns
            WorkspaceModel(null, emptyList(), emptyList(), emptyList()) { _, _ -> "fp" }

        indexingService = SymbolIndexingService(
            ioDispatcher = testDispatcher,
            workerSessionManager = workerSessionManager,
            workspaceManager = workspaceManager,
            ownership = ownership,
        )
    }

    @Test
    fun `a file opened while its disk copy is parsed keeps the buffer index`(): Unit = runBlocking {
        val file = tempDir.resolve("race.groovy").apply {
            createFile()
            writeText("class Disk {}")
        }
        val uri = file.toUri()
        var open = false
        val racing = SymbolIndexingService(testDispatcher, workerSessionManager, workspaceManager, ownership) { open }
        val bufferIndex = racing.ensureIndexed(ownership.begin(uri), "class Buffer {}") { mockk(relaxed = true) }
        coEvery { workerSessionManager.parse(any<ParseRequest>()) } answers {
            open = true // the user opens the file mid-parse
            createMockParseResult()
        }

        racing.indexFile(uri)

        assertSame(bufferIndex, racing.getSymbolIndex(uri))
    }

    @Test
    fun `getSymbolIndex returns null when nothing is indexed`() {
        val uri = URI.create("file:///test.groovy")

        val result = indexingService.getSymbolIndex(uri)

        assertNull(result)
    }

    @Test
    fun `getSymbolIndex returns from cache if available`(): Unit = runBlocking {
        val uri = URI.create("file:///test.groovy")
        val file = tempDir.resolve("test.groovy").apply {
            createFile()
            writeText("class Test {}")
        }

        // Mock parse result
        val parseResult = createMockParseResult()
        coEvery { workerSessionManager.parse(any<ParseRequest>()) } returns parseResult

        // Index the file first
        indexingService.indexFile(file.toUri())

        // Now retrieve from cache
        val result = indexingService.getSymbolIndex(file.toUri())

        assertNotNull(result)
    }

    @Test
    fun `ensureIndexed returns nothing for a retired ticket even when the stored index matches (#1399)`() {
        val uri = URI.create("file:///stale.groovy")
        indexingService.ensureIndexed(ownership.begin(uri), "class A {}") { mockk(relaxed = true) }
        val stale = ownership.begin(uri)
        ownership.retire(uri)

        val result = indexingService.ensureIndexed(stale, "class A {}") { error("must not rebuild") }

        assertNull(result, "a retired ticket must not report the index as committed for it")
    }

    @Test
    fun `ensureIndexed builds once per content and rebuilds when content changes`() {
        val uri = URI.create("file:///test.groovy")
        val astModel = mockk<GroovyAstModel>(relaxed = true)

        val first = indexingService.ensureIndexed(ownership.begin(uri), "class A {}") { astModel }
        val again = indexingService.ensureIndexed(ownership.begin(uri), "class A {}") { error("must not rebuild") }
        val changed = indexingService.ensureIndexed(ownership.begin(uri), "class B {}") { astModel }

        assertNotNull(first)
        assertSame(first, again)
        assertNotSame(first, changed)
        assertSame(changed, indexingService.getSymbolIndex(uri))
    }

    @Test
    fun `indexFile returns SymbolIndex for valid file`(): Unit = runBlocking {
        val file = tempDir.resolve("test.groovy").apply {
            createFile()
            writeText("class Test {}")
        }

        val parseResult = createMockParseResult()
        coEvery { workerSessionManager.parse(any<ParseRequest>()) } returns parseResult

        val result = indexingService.indexFile(file.toUri())

        assertNotNull(result)
    }

    @Test
    fun `indexFile returns null for non-existent file`(): Unit = runBlocking {
        val uri = URI.create("file:///does-not-exist.groovy")

        val result = indexingService.indexFile(uri)

        assertNull(result)
    }

    @Test
    fun `indexFile caches result in LRU cache`(): Unit = runBlocking {
        val file = tempDir.resolve("test.groovy").apply {
            createFile()
            writeText("class Test {}")
        }

        val parseResult = createMockParseResult()
        coEvery { workerSessionManager.parse(any<ParseRequest>()) } returns parseResult

        indexingService.indexFile(file.toUri())
        val cachedResult = indexingService.getSymbolIndex(file.toUri())

        assertNotNull(cachedResult)
    }

    @Test
    fun `indexFile skips indexing if already cached`(): Unit = runBlocking {
        val file = tempDir.resolve("test.groovy").apply {
            createFile()
            writeText("class Test {}")
        }

        val parseResult = createMockParseResult()
        coEvery { workerSessionManager.parse(any<ParseRequest>()) } returns parseResult

        // Index twice
        val result1 = indexingService.indexFile(file.toUri())
        val result2 = indexingService.indexFile(file.toUri())

        assertNotNull(result1)
        assertNotNull(result2)
        assertSame(result1, result2)
    }

    @Test
    fun `indexAllWorkspaceSources indexes all files`(): Unit = runBlocking {
        val file1 = tempDir.resolve("test1.groovy").apply {
            createFile()
            writeText("class Test1 {}")
        }
        val file2 = tempDir.resolve("test2.groovy").apply {
            createFile()
            writeText("class Test2 {}")
        }

        val parseResult = createMockParseResult()
        coEvery { workerSessionManager.parse(any<ParseRequest>()) } returns parseResult

        indexingService.indexAllWorkspaceSources(listOf(file1.toUri(), file2.toUri()))

        val indices = indexingService.getAllSymbolIndices()
        assertEquals(2, indices.size)
    }

    @Test
    fun `indexAllWorkspaceSources reports progress after each batch`(): Unit = runBlocking {
        // One full batch of ten and a partial one of two
        val uris = (1..12).map { n ->
            val file = tempDir.resolve("test$n.groovy")
            file.writeText("class Test$n {}")
            file.toUri()
        }

        val parseResult = createMockParseResult()
        coEvery { workerSessionManager.parse(any<ParseRequest>()) } returns parseResult

        val progressUpdates = mutableListOf<Pair<Int, Int>>()
        indexingService.indexAllWorkspaceSources(
            uris = uris,
            onProgress = { indexed, total ->
                progressUpdates.add(indexed to total)
            },
        )

        assertEquals(listOf(10 to 12, 12 to 12), progressUpdates)
    }

    @Test
    fun `indexAllWorkspaceSources never reports an earlier count after a later one`(): Unit = runBlocking {
        val uris = (1..2).map { n ->
            val file = tempDir.resolve("order$n.groovy")
            file.writeText("class Order$n {}")
            file.toUri()
        }
        coEvery { workerSessionManager.parse(any<ParseRequest>()) } returns createMockParseResult()
        val reported = CopyOnWriteArrayList<Int>()
        val finalReported = CountDownLatch(1)

        val pool = Executors.newFixedThreadPool(uris.size).asCoroutineDispatcher()
        pool.use {
            val parallel = SymbolIndexingService(pool, workerSessionManager, workspaceManager, ownership)
            parallel.indexAllWorkspaceSources(uris) { indexed, total ->
                // A report of an earlier count that is slow to reach the client (a blocking write) must not be
                // overtaken by the final one: wait until the final count was reported, then record this one.
                if (indexed < total) finalReported.await(WAIT_SECONDS, TimeUnit.SECONDS)
                reported += indexed
                if (indexed == total) finalReported.countDown()
            }
        }

        assertEquals(reported.sorted(), reported.toList(), "progress went backwards: $reported")
        assertEquals(uris.size, reported.last())
    }

    @Test
    fun `indexAllWorkspaceSources continues on individual failures`(): Unit = runBlocking {
        val validFile = tempDir.resolve("valid.groovy").apply {
            createFile()
            writeText("class Valid {}")
        }
        val invalidUri = URI.create("file:///does-not-exist.groovy")

        val parseResult = createMockParseResult()
        coEvery { workerSessionManager.parse(any<ParseRequest>()) } returns parseResult

        // Should not throw, continues with valid file
        indexingService.indexAllWorkspaceSources(listOf(validFile.toUri(), invalidUri))

        val indices = indexingService.getAllSymbolIndices()
        assertEquals(1, indices.size)
    }

    @Test
    fun `indexAllWorkspaceSources handles empty list`(): Unit = runBlocking {
        indexingService.indexAllWorkspaceSources(emptyList())
        val indices = indexingService.getAllSymbolIndices()
        assertEquals(0, indices.size)
    }

    @Test
    fun `getAllSymbolIndices merges disk-indexed and compile-indexed files`(): Unit = runBlocking {
        val file1 = tempDir.resolve("test1.groovy").apply {
            createFile()
            writeText("class Test1 {}")
        }
        val file2 = tempDir.resolve("test2.groovy").apply {
            createFile()
            writeText("class Test2 {}")
        }

        val parseResult = createMockParseResult()
        coEvery { workerSessionManager.parse(any<ParseRequest>()) } returns parseResult

        // Index file1
        indexingService.indexFile(file1.toUri())

        // Index file2 from a compile result rather than from disk
        val astModel = mockk<GroovyAstModel>(relaxed = true)
        indexingService.ensureIndexed(ownership.begin(file2.toUri()), "class Test2 {}") { astModel }

        val allIndices = indexingService.getAllSymbolIndices()

        assertEquals(2, allIndices.size)
        assertTrue(allIndices.containsKey(file1.toUri()))
        assertTrue(allIndices.containsKey(file2.toUri()))
    }

    @Test
    fun `invalidate removes the entry`(): Unit = runBlocking {
        val file = tempDir.resolve("test.groovy").apply {
            createFile()
            writeText("class Test {}")
        }

        val parseResult = createMockParseResult()
        coEvery { workerSessionManager.parse(any<ParseRequest>()) } returns parseResult

        indexingService.indexFile(file.toUri())
        indexingService.invalidate(file.toUri())

        val result = indexingService.getSymbolIndex(file.toUri())
        val allIndices = indexingService.getAllSymbolIndices()

        assertNull(result)
        assertEquals(0, allIndices.size)
    }

    @Test
    fun `clear removes all entries`(): Unit = runBlocking {
        val file1 = tempDir.resolve("test1.groovy").apply {
            createFile()
            writeText("class Test1 {}")
        }
        val file2 = tempDir.resolve("test2.groovy").apply {
            createFile()
            writeText("class Test2 {}")
        }

        val parseResult = createMockParseResult()
        coEvery { workerSessionManager.parse(any<ParseRequest>()) } returns parseResult

        indexingService.indexFile(file1.toUri())
        indexingService.indexFile(file2.toUri())
        indexingService.clear()

        val allIndices = indexingService.getAllSymbolIndices()
        assertEquals(0, allIndices.size)
    }

    @Test
    fun `indexFile closes the transient compilation classloader after extracting symbols`(): Unit = runBlocking {
        val file = tempDir.resolve("closeLoader.groovy").apply {
            createFile()
            writeText("class CloseLoader {}")
        }

        val parseResult = createMockParseResult()
        val classLoader = parseResult.compilationUnit.classLoader
        coEvery { workerSessionManager.parse(any<ParseRequest>()) } returns parseResult

        val indexed = indexingService.indexFile(file.toUri())

        assertNotNull(indexed)
        verify(exactly = 1) { classLoader.close() }
    }

    @Test
    fun `getAllSymbolIndices reuses cached sorted snapshot until generation or shadows change`() {
        val uriA = URI.create("file:///A.groovy")
        val uriB = URI.create("file:///B.groovy")
        var hidden = emptySet<URI>()
        val service = SymbolIndexingService(
            ioDispatcher = testDispatcher,
            workerSessionManager = workerSessionManager,
            workspaceManager = workspaceManager,
            ownership = ownership,
            shadowed = { hidden },
        )
        val astModel = mockk<GroovyAstModel>(relaxed = true)
        service.ensureIndexed(ownership.begin(uriB), "class B {}") { astModel }
        service.ensureIndexed(ownership.begin(uriA), "class A {}") { astModel }

        val first = service.getAllSymbolIndices()
        val second = service.getAllSymbolIndices()
        assertSame(first, second, "Unchanged generation and shadow set must reuse sorted snapshot")
        assertEquals(listOf(uriA, uriB), first.keys.toList())

        hidden = setOf(uriA)
        val filtered = service.getAllSymbolIndices()
        val filteredAgain = service.getAllSymbolIndices()
        assertNotSame(first, filtered)
        assertSame(filtered, filteredAgain)
        assertEquals(listOf(uriB), filtered.keys.toList())

        service.invalidate(uriB)
        val afterInvalidate = service.getAllSymbolIndices()
        assertNotSame(filtered, afterInvalidate)
        assertTrue(afterInvalidate.isEmpty())
    }

    // Helper methods

    private fun createMockParseResult(): ParseResult {
        val moduleNode = mockk<ModuleNode>(relaxed = true)
        val astModel = mockk<GroovyAstModel>(relaxed = true)

        return ParseResult(
            ast = moduleNode,
            astModel = astModel,
            diagnostics = emptyList(),
            symbolTable = mockk(relaxed = true),
            tokenIndex = mockk(relaxed = true),
            compilationUnit = mockk(relaxed = true),
            sourceUnit = mockk(relaxed = true),
        )
    }

    private companion object {
        const val WAIT_SECONDS = 10L
    }
}
