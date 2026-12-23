// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.indexing.WorkspaceSymbolIndex
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.gvy.semantics.db.GroovySemanticDB
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.io.TempDir
import java.lang.ref.Reference
import java.lang.ref.WeakReference
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The workspace compile gives each file the sources it refers to, not the whole workspace (#1571). */
class WorkspaceCompileScopeTest {
    @TempDir
    lateinit var root: Path

    private val open = ConcurrentHashMap.newKeySet<URI>()
    private val worker = RecordingSession()
    private val workers = WorkerSessionManager(worker) { worker }
    private val workspace = WorkspaceManager()
    private val ownership = ArtifactOwnership()
    private val symbols = SymbolIndexingService(
        workerSessionManager = workers,
        workspaceManager = workspace,
        ownership = ownership,
        isOpen = { it in open },
    )
    private val index = WorkspaceSymbolIndex(GroovySemanticDB())
    private val compiler = WorkspaceCompiler(
        workers,
        workspace,
        SemanticIndexer(index),
        ownership = ownership,
        symbolIndexer = symbols,
    )

    @Test
    fun `a file compiles with the classes it refers to and nothing else`(): Unit = runBlocking {
        val sources = pairs(PAIRS)

        compiler.compileWorkspace()

        sources.forEach { (base, user) ->
            assertEquals(setOf(base), worker.sourcesCompiledWith(base), "a class that refers to no other")
            assertEquals(setOf(base, user), worker.sourcesCompiledWith(user), "a class and its superclass")
        }
    }

    @Test
    fun `the sources compiled grow with the workspace, not with its square`(): Unit = runBlocking {
        pairs(PAIRS)
        compiler.compileWorkspace()
        val small = worker.sourcesCompiled()

        pairs(PAIRS * GROWTH)
        worker.compiles.clear()
        compiler.compileWorkspace()

        assertEquals(small * GROWTH, worker.sourcesCompiled())
    }

    @Test
    fun `a call to a class in a file with another name is still found`(): Unit = runBlocking {
        val declaring = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
        val calling = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
        workspace.initializeWorkspace(root)

        compiler.compileWorkspace()

        assertTrue(calling in filesReferencing("area", declaring))
    }

    @Test
    fun `a call to a class in a file of the same name is still found`(): Unit = runBlocking {
        val declaring = write("Circle.groovy", "class Circle {\n    def area() { 1 }\n}\n")
        val calling = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
        workspace.initializeWorkspace(root)

        val result = compiler.compileWorkspace()

        assertEquals(emptyList(), result.errors)
        assertTrue(calling in filesReferencing("area", declaring))
    }

    /** An open file is indexed by its own compile, so its classes can be missing from the index for a while. */
    @Test
    fun `an open file that is not indexed yet is still visible to the others`(): Unit = runBlocking {
        val declaring = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
        val calling = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
        open.add(declaring)
        workspace.initializeWorkspace(root)

        compiler.compileWorkspace()

        assertTrue(calling in filesReferencing("area", declaring))
    }

    /** Having a file open while the server starts is the usual case, so it must not join every compile. */
    @Test
    fun `an open file that is not indexed yet joins only the compiles that refer to it`(): Unit = runBlocking {
        val declaring = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
        val calling = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
        val other = write("Other.groovy", "class Other {}\n")
        open.add(declaring)
        workspace.initializeWorkspace(root)

        compiler.compileWorkspace()

        assertEquals(setOf(calling, declaring), worker.sourcesCompiledWith(calling))
        assertEquals(setOf(other), worker.sourcesCompiledWith(other))
    }

    @Test
    fun `a file that does not parse is not added to the compiles of the others`(): Unit = runBlocking {
        val broken = write("Broken.groovy", "class Broken { this is not groovy }")
        val good = write("Good.groovy", "class Good {}")
        workspace.initializeWorkspace(root)

        val result = compiler.compileWorkspace()

        assertEquals(setOf(good), worker.sourcesCompiledWith(good))
        assertEquals(setOf(broken), result.errors.map { it.uri }.toSet())
    }

    @Test
    fun `the result does not keep the compiled modules alive`(): Unit = runBlocking {
        pairs(PAIRS)

        val result = compiler.compileWorkspace()

        assertEquals(PAIRS * 2, result.compiled.size)
        val modules = worker.modules.toList()
        assertTrue(modules.isNotEmpty())
        repeat(GC_ATTEMPTS) {
            System.gc()
            Thread.sleep(GC_PAUSE_MS)
        }
        assertEquals(0, modules.count { it.get() != null }, "modules still reachable after the compile")
        Reference.reachabilityFence(result)
        Reference.reachabilityFence(index)
    }

    /** [count] pairs of files: a class, and one extending it from a file not named after either. */
    private fun pairs(count: Int): List<Pair<URI, URI>> {
        val written = (0 until count).map { i ->
            write("base$i.groovy", "class Base$i {\n    def step() { 1 }\n}\n") to
                write("user$i.groovy", "class User$i extends Base$i {\n    def go() { step() }\n}\n")
        }
        workspace.initializeWorkspace(root)
        return written
    }

    private fun write(name: String, content: String): URI {
        val file = root.resolve("src").resolve(name)
        Files.createDirectories(file.parent)
        return Files.writeString(file, content).toUri()
    }

    private fun filesReferencing(method: String, declaredIn: URI): Set<URI> {
        val id = assertNotNull(index.getDocument(declaredIn)).symbols.first { it.name == method }.symbol
        return index.findReferences(id).map { URI.create(it.uri) }.toSet()
    }

    /** Parses for real and records, for each semantic compile, the sources its unit ended up holding. */
    private class RecordingSession : WorkerSession {
        private val parser = GroovyParserFacade()
        val compiles = ConcurrentHashMap<URI, Set<URI>>()
        val modules = ConcurrentLinkedQueue<WeakReference<Any>>()

        override fun parse(request: ParseRequest): ParseResult {
            val result = parser.parse(request)
            if (request.compilePhase == Phases.SEMANTIC_ANALYSIS) {
                compiles[request.uri] = result.compilationUnit.iterator().asSequence()
                    .mapTo(HashSet()) { source -> asUri(source.name) }
                result.ast?.let { modules.add(WeakReference(it)) }
            }
            return result
        }

        fun sourcesCompiledWith(uri: URI): Set<URI> = compiles.getValue(uri)

        fun sourcesCompiled(): Int = compiles.values.sumOf { it.size }

        private fun asUri(name: String): URI =
            if (name.startsWith("file:")) Path.of(URI.create(name)).toUri() else Path.of(name).toUri()
    }

    private companion object {
        const val PAIRS = 6
        const val GROWTH = 3
        const val GC_ATTEMPTS = 5
        const val GC_PAUSE_MS = 20L
    }
}
