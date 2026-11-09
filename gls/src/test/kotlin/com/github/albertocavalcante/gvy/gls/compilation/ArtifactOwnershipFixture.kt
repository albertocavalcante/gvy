package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.ast.symbols.SymbolIndex
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.gvy.semantics.db.SemanticDocument
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Real facade and artifacts; only the shared worker's parse-return boundary is controlled. */
internal class ArtifactOwnershipFixture(val directory: Path, dispatcher: CoroutineDispatcher) {
    val path: Path = directory.resolve("src/Example.groovy")
    val uri = path.toUri()
    val content = "class Example { String oldMember }"
    val documents = DocumentProvider()
    val service = GroovyCompilationService(ioDispatcher = dispatcher, documentProvider = documents)
    val requests = ConcurrentLinkedQueue<ParseRequest>()
    val workerObservations = ConcurrentLinkedQueue<WorkerObservation>()
    private class ParseHook(val matches: (ParseRequest) -> Boolean, val action: (ParseRequest, ParseResult) -> Unit)

    data class PublishedArtifacts(val parsed: ParseResult, val symbols: SymbolIndex, val semantic: SemanticDocument)
    data class WorkerObservation(val request: ParseRequest, val session: WorkerSession)

    private val nextParse = AtomicReference<ParseHook?>(null)
    private val hookHits = AtomicInteger()
    private val manager: WorkerSessionManager = readField(service, "workerSessionManager")
    private val activeSession: AtomicReference<WorkerSession> = readField(manager, "activeSession")

    var afterParse: ((ParseRequest, ParseResult) -> Unit)?
        get() = nextParse.get()?.action
        set(value) = nextParse.set(value?.let { ParseHook({ request -> request.uri == uri }, it) })

    val parseHookHits: Int get() = hookHits.get()

    init {
        Files.createDirectories(path.parent)
        Files.writeString(path, content)
        service.workspaceManager.initializeWorkspace(directory)
        // Every facade consumer must keep using the same real manager; no spy copies its fields.
        assertSame(manager, readField<WorkerSessionManager>(service.parseResultAccessor, "workerSessionManager"))
        assertSame(manager, readField<WorkerSessionManager>(service.symbolIndexingService, "workerSessionManager"))
        val orchestrator: CompilationOrchestrator = readField(service, "orchestrator")
        assertSame(manager, readField<WorkerSessionManager>(orchestrator, "workerSessionManager"))
        assertSame(manager, readField<WorkerSessionManager>(service.getWorkspaceCompiler(), "workerSessionManager"))
        observeCurrentWorker()
    }

    /** Call again after selecting another worker; the selected real session remains the delegate. */
    fun observeCurrentWorker() {
        val delegate = activeSession.get()
        if (delegate is ObservedSession) return
        assertTrue(activeSession.compareAndSet(delegate, ObservedSession(delegate)))
    }

    fun selectedWorkerSession(): WorkerSession =
        activeSession.get().let { if (it is ObservedSession) it.delegate else it }

    private inner class ObservedSession(val delegate: WorkerSession) : WorkerSession {
        override fun parse(request: ParseRequest): ParseResult {
            requests += request
            workerObservations += WorkerObservation(request, delegate)
            val result = delegate.parse(request)
            val hook = nextParse.get()
            if (hook != null && hook.matches(request) && nextParse.compareAndSet(hook, null)) {
                hookHits.incrementAndGet()
                hook.action(request, result)
            }
            return result
        }
    }

    fun updateContext(version: String) {
        val dependency = Files.createDirectories(directory.resolve("dependencies-$version"))
        val sources = Files.createDirectories(directory.resolve("sources-$version"))
        service.updateWorkspaceModel(directory, listOf(dependency), listOf(sources))
    }

    fun assertEmpty() {
        assertNull(service.getParseResult(uri), "Retired parse result must not return")
        assertNull(service.getSymbolStorage(uri), "Retired symbol facts must not return")
        assertNull(service.getWorkspaceSymbolIndex()?.getDocument(uri), "Retired semantic facts must not return")
    }

    fun assertPublished(source: String, member: String = "oldMember"): PublishedArtifacts {
        assertEquals(source, service.getCompiledContent(uri))
        val parsed = assertNotNull(service.getParseResult(uri))
        assertNotNull(parsed.ast)
        val symbols = assertNotNull(service.getSymbolStorage(uri))
        val semantic = assertNotNull(service.getWorkspaceSymbolIndex()?.getDocumentSnapshot(uri))
        assertEquals(source, semantic.sourceText)
        val symbolNames = symbols.getSymbols(uri).map { it.name }
        val semanticNames = semantic.document.symbols.map { it.name }
        assertContains(symbolNames, member)
        assertContains(semanticNames, member)
        for (retired in setOf("oldMember", "currentMember", "recoveredMember") - member) {
            assertFalse(retired in symbolNames, "Retired symbol $retired must not survive")
            assertFalse(retired in semanticNames, "Retired semantic fact $retired must not survive")
        }
        return PublishedArtifacts(parsed, symbols, semantic.document)
    }

    fun assertSamePublication(expected: PublishedArtifacts) {
        assertSame(expected.parsed, service.getParseResult(uri))
        assertSame(expected.symbols, service.getSymbolStorage(uri))
        assertSame(expected.semantic, service.getWorkspaceSymbolIndex()?.getDocument(uri))
    }

    suspend fun finishRetired(action: suspend () -> CompilationResult) {
        try {
            assertEquals(content, action().sourceText)
        } catch (_: CancellationException) {
            // Retirement may cancel old work; cancellation of this enclosing test must propagate.
            currentCoroutineContext().ensureActive()
        }
    }

    companion object {
        private inline fun <reified T : Any> readField(owner: Any, name: String): T =
            T::class.java.cast(owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner))
    }
}
