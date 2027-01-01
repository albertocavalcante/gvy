// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.indexing.WorkspaceSymbolIndex
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.gvy.semantics.db.GroovySemanticDB
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that workspace compiles retry publications retired by a newer generation, omit files that remain refused
 * after max repeats from upToDate, and recheck queued refreshes once they acquire their turn (#3213).
 */
class WorkspaceCompilerRefusedPublicationTest {
    @TempDir
    lateinit var root: Path

    private fun write(name: String, content: String): URI {
        val file = root.resolve("src").resolve(name)
        Files.createDirectories(file.parent)
        return Files.writeString(file, content).toUri()
    }

    private fun filesReferencing(index: WorkspaceSymbolIndex, method: String, declaredIn: URI): Set<URI> {
        val doc = assertNotNull(index.getDocument(declaredIn), "missing semantic document for $declaredIn")
        val id = doc.symbols.first { it.name == method }.symbol
        return (index.findReferences(id) - index.findDefinition(id)).filterNotNull().map { URI.create(it.uri) }.toSet()
    }

    private fun decoratedService(beforeSemanticCompile: (URI) -> Unit): GroovyCompilationService =
        GroovyCompilationService(
            documentProvider = DocumentProvider(),
            workerSessionDecorator = { delegate ->
                object : WorkerSession {
                    override fun parse(request: ParseRequest): ParseResult {
                        if (request.compilePhase == Phases.SEMANTIC_ANALYSIS) {
                            beforeSemanticCompile(request.uri)
                        }
                        return delegate.parse(request)
                    }
                }
            },
        )

    @Test
    fun `a source created during startup compile does not leave closed files out of the semantic index`(): Unit =
        runBlocking {
            val shapes = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
            val uses = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
            val serviceRef = AtomicReference<GroovyCompilationService>()
            val injected = AtomicBoolean(false)
            val createdOther = AtomicReference<URI>()
            val service = decoratedService { uri ->
                if (uri == uses && injected.compareAndSet(false, true)) {
                    val other = write("Other.groovy", "class Other {}\n")
                    createdOther.set(other)
                    serviceRef.get().onWorkspaceSourcesChanged(created = listOf(Path.of(other)), deleted = emptyList())
                }
            }
            serviceRef.set(service)
            try {
                service.workspaceManager.initializeWorkspace(root)
                val index = checkNotNull(service.getWorkspaceSymbolIndex())

                service.getWorkspaceCompiler().compileWorkspace()

                assertTrue(injected.get(), "precondition: hook fired during startup compile")
                assertNotNull(index.getDocument(shapes), "Shapes.groovy should be indexed")
                assertNotNull(index.getDocument(uses), "Uses.groovy should be indexed despite mid-compile retirement")
                assertEquals(setOf(uses), filesReferencing(index, "area", shapes))

                val other = assertNotNull(createdOther.get())
                service.refreshSemanticFromDisk(listOf(other))
                assertNotNull(index.getDocument(other), "Other.groovy should be indexed after follow-up refresh")
                assertNotNull(index.getDocument(uses), "Uses.groovy should remain indexed")
                assertEquals(setOf(uses), filesReferencing(index, "area", shapes))
            } finally {
                service.shutdown()
            }
        }

    @Test
    fun `a source created during refresh does not leave a dependent file stale`(): Unit = runBlocking {
        val old = write("Shapes.groovy", "class Circle {\n    def area(a) { 1 }\n}\n")
        val uses = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area(1) }\n}\n")
        val serviceRef = AtomicReference<GroovyCompilationService>()
        val armed = AtomicBoolean(false)
        val injected = AtomicBoolean(false)
        val createdOther = AtomicReference<URI>()
        val service = decoratedService { uri ->
            if (armed.get() && uri == uses && injected.compareAndSet(false, true)) {
                val other = write("Other.groovy", "class Other {}\n")
                createdOther.set(other)
                serviceRef.get().onWorkspaceSourcesChanged(created = listOf(Path.of(other)), deleted = emptyList())
            }
        }
        serviceRef.set(service)
        try {
            service.workspaceManager.initializeWorkspace(root)
            val index = checkNotNull(service.getWorkspaceSymbolIndex())
            service.getWorkspaceCompiler().compileWorkspace()

            Files.delete(Path.of(old))
            val geometry = write("Geometry.groovy", "class Circle {\n    def area(int a) { 1 }\n}\n")
            service.onWorkspaceSourcesChanged(created = listOf(Path.of(geometry)), deleted = listOf(Path.of(old)))
            service.invalidateCache(old)
            armed.set(true)

            service.refreshSemanticFromDisk(listOf(geometry))
            val other = assertNotNull(createdOther.get(), "precondition: hook fired during refresh")
            service.refreshSemanticFromDisk(listOf(other))

            assertNotNull(index.getDocument(geometry), "Geometry.groovy should be indexed")
            assertNotNull(index.getDocument(uses), "Uses.groovy should be indexed")
            assertNotNull(index.getDocument(other), "Other.groovy should be indexed")
            assertEquals(setOf(uses), filesReferencing(index, "area", geometry))
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `a source created during refresh does not leave the new file missing from the semantic index`(): Unit =
        runBlocking {
            val old = write("Shapes.groovy", "class Circle {\n    def area(a) { 1 }\n}\n")
            val uses = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area(1) }\n}\n")
            val serviceRef = AtomicReference<GroovyCompilationService>()
            val geometryRef = AtomicReference<URI>()
            val injected = AtomicBoolean(false)
            val createdOther = AtomicReference<URI>()
            val service = decoratedService { uri ->
                if (uri == geometryRef.get() && injected.compareAndSet(false, true)) {
                    val other = write("Other.groovy", "class Other {}\n")
                    createdOther.set(other)
                    serviceRef.get().onWorkspaceSourcesChanged(created = listOf(Path.of(other)), deleted = emptyList())
                }
            }
            serviceRef.set(service)
            try {
                service.workspaceManager.initializeWorkspace(root)
                val index = checkNotNull(service.getWorkspaceSymbolIndex())
                service.getWorkspaceCompiler().compileWorkspace()

                Files.delete(Path.of(old))
                val geometry = write("Geometry.groovy", "class Circle {\n    def area(int a) { 1 }\n}\n")
                geometryRef.set(geometry)
                service.onWorkspaceSourcesChanged(created = listOf(Path.of(geometry)), deleted = listOf(Path.of(old)))
                service.invalidateCache(old)

                service.refreshSemanticFromDisk(listOf(geometry))
                val other = assertNotNull(createdOther.get(), "precondition: hook fired during refresh")
                service.refreshSemanticFromDisk(listOf(other))

                assertNotNull(index.getDocument(geometry), "Geometry.groovy should be indexed despite retirement")
                assertNotNull(index.getDocument(uses), "Uses.groovy should be indexed")
                assertNotNull(index.getDocument(other), "Other.groovy should be indexed")
                assertEquals(setOf(uses), filesReferencing(index, "area", geometry))
            } finally {
                service.shutdown()
            }
        }

    @Test
    fun `a file still refused after max repeats is omitted from upToDate and compiled on the next refresh`(): Unit =
        runBlocking {
            val shapes = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
            val uses = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
            val serviceRef = AtomicReference<GroovyCompilationService>()
            val usesAttempts = AtomicInteger(0)
            val service = decoratedService { uri ->
                if (uri == uses && usesAttempts.incrementAndGet() <= EXHAUSTING_ATTEMPTS) {
                    // Retires every attempt in the first batch without changing sources (as restampTargets does).
                    serviceRef.get().clearCompileCaches()
                }
            }
            serviceRef.set(service)
            try {
                service.workspaceManager.initializeWorkspace(root)
                val index = checkNotNull(service.getWorkspaceSymbolIndex())

                service.getWorkspaceCompiler().compileWorkspace()

                assertEquals(EXHAUSTING_ATTEMPTS, usesAttempts.get(), "first pass plus MAX_REPEATS retries")
                assertNull(index.getDocument(uses), "precondition: every attempt in the exhausted batch was refused")

                // No URI passed and workspace.sources unchanged: only omitting Uses from upToDate triggers compilation.
                service.refreshSemanticFromDisk(emptyList())

                assertNotNull(index.getDocument(uses), "omitted file must be compiled and indexed on the next refresh")
                assertEquals(setOf(uses), filesReferencing(index, "area", shapes))
            } finally {
                service.shutdown()
            }
        }

    @Test
    fun `a file refused after max repeats during same-source refresh is omitted from upToDate and retried`(): Unit =
        runBlocking {
            val shapes = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
            val uses = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
            val serviceRef = AtomicReference<GroovyCompilationService>()
            val armed = AtomicBoolean(false)
            val shapesAttempts = AtomicInteger(0)
            val service = decoratedService { uri ->
                if (armed.get() && uri == shapes && shapesAttempts.incrementAndGet() <= EXHAUSTING_ATTEMPTS) {
                    serviceRef.get().clearCompileCaches()
                }
            }
            serviceRef.set(service)
            try {
                service.workspaceManager.initializeWorkspace(root)
                val index = checkNotNull(service.getWorkspaceSymbolIndex())
                service.getWorkspaceCompiler().compileWorkspace()
                val oldArea = assertNotNull(index.getDocument(shapes)).symbols.first { it.name == "area" }.symbol

                write("Shapes.groovy", "class Circle {\n    def area(int scale = 1) { scale }\n}\n")
                armed.set(true)
                service.refreshSemanticFromDisk(listOf(shapes))

                assertEquals(EXHAUSTING_ATTEMPTS, shapesAttempts.get(), "first pass plus MAX_REPEATS retries")
                assertEquals(
                    oldArea,
                    assertNotNull(index.getDocument(shapes)).symbols.first { it.name == "area" }.symbol,
                    "precondition: refused refresh must not have published the new signature",
                )

                // No URI passed and workspace.sources unchanged: only omitting Shapes from upToDate triggers retry.
                service.refreshSemanticFromDisk(emptyList())

                val newArea = assertNotNull(index.getDocument(shapes)).symbols.first { it.name == "area" }.symbol
                assertTrue(newArea != oldArea, "retried refresh must publish the updated signature")
                assertEquals(setOf(uses), filesReferencing(index, "area", shapes))
            } finally {
                service.shutdown()
            }
        }

    @Test
    fun `a queued refresh rechecks that its files still exist, changed, and are closed`(): Unit = runBlocking {
        val alreadyRefreshed = write("AlreadyRefreshed.groovy", "class AlreadyRefreshed { def v() { 1 } }\n")
        val deleted = write("Deleted.groovy", "class Deleted { def v() { 1 } }\n")
        val opened = write("Opened.groovy", "class Opened { def v() { 1 } }\n")

        val open = ConcurrentHashMap.newKeySet<URI>()
        val armedHold = AtomicBoolean(false)
        val queuedCheckedOpened = CompletableDeferred<Unit>()
        val watchOpened = AtomicBoolean(false)
        val holdStarted = CompletableDeferred<Unit>()
        val releaseHold = CompletableDeferred<Unit>()
        val semanticCounts = ConcurrentHashMap<URI, AtomicInteger>()
        val parser = GroovyParserFacade()
        val worker = object : WorkerSession {
            override fun parse(request: ParseRequest): ParseResult {
                if (request.compilePhase == Phases.SEMANTIC_ANALYSIS) {
                    if (armedHold.get() && request.uri == alreadyRefreshed && holdStarted.complete(Unit)) {
                        runBlocking { withTimeout(WAIT_LIMIT) { releaseHold.await() } }
                    }
                    semanticCounts.computeIfAbsent(request.uri) { AtomicInteger(0) }.incrementAndGet()
                }
                return parser.parse(request)
            }
        }
        val workers = WorkerSessionManager(worker) { worker }
        val workspace = WorkspaceManager()
        val index = WorkspaceSymbolIndex(GroovySemanticDB())
        val indexer = SemanticIndexer(
            index,
            isOpen = { uri ->
                if (watchOpened.get() && uri == opened) {
                    queuedCheckedOpened.complete(Unit)
                }
                uri in open
            },
        )
        val compiler = WorkspaceCompiler(workers, workspace, indexer)

        workspace.initializeWorkspace(root)
        compiler.compileWorkspace()
        semanticCounts.clear()

        // Modify all three files on disk so the queued refresh sees all three as stale before waiting on the turn.
        write("AlreadyRefreshed.groovy", "class AlreadyRefreshed { def v() { 2 } }\n")
        write("Deleted.groovy", "class Deleted { def v() { 2 } }\n")
        write("Opened.groovy", "class Opened { def v() { 2 } }\n")

        armedHold.set(true)
        val first = async(Dispatchers.Default) { compiler.refreshFromDisk(listOf(alreadyRefreshed)) }
        withTimeout(WAIT_LIMIT) { holdStarted.await() }

        watchOpened.set(true)
        val queued = async(Dispatchers.Default) {
            compiler.refreshFromDisk(listOf(alreadyRefreshed, deleted, opened))
        }
        withTimeout(WAIT_LIMIT) { queuedCheckedOpened.await() }

        // While the first refresh still holds the compiler turn (before publishing), delete one file and open another.
        Files.delete(Path.of(deleted))
        open.add(opened)
        releaseHold.complete(Unit)

        withTimeout(WAIT_LIMIT) {
            first.await()
            queued.await()
        }

        assertEquals(1, semanticCounts[alreadyRefreshed]?.get(), "already-refreshed file must not compile twice")
        assertNull(semanticCounts[deleted], "file deleted while waiting must not be compiled")
        assertNull(index.getDocument(deleted), "file deleted while waiting must lose its document")
        assertNull(semanticCounts[opened], "file opened while waiting must not be compiled from disk")
        assertFalse(indexer.isCurrent(opened, "class Opened { def v() { 2 } }\n"))
    }

    private companion object {
        const val EXHAUSTING_ATTEMPTS = 4
        val WAIT_LIMIT = 15.seconds
    }
}
