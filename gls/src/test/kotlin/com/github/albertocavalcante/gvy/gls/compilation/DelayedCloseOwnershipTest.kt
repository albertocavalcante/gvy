package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.services.GroovyTextDocumentService
import com.github.albertocavalcante.gvy.gls.services.GroovyTextDocumentServiceOptions
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DelayedCloseOwnershipTest {
    @Test
    fun `delayed untitled close cleanup preserves a reopened buffer with changed content`(): Unit = runTest {
        assertReopenedFactsSurvive("class Example { String currentMember }", "currentMember")
    }

    @Test
    fun `delayed untitled close cleanup preserves a reopened buffer with identical content`(): Unit = runTest {
        assertReopenedFactsSurvive(ORIGINAL, "oldMember")
    }

    private suspend fun TestScope.assertReopenedFactsSurvive(source: String, member: String) {
        val uri = URI.create("untitled:DelayedClose.groovy")
        val documents = DocumentProvider().apply { put(uri, ORIGINAL, 1) }
        val compilation = GroovyCompilationService(
            ioDispatcher = StandardTestDispatcher(testScheduler),
            documentProvider = documents,
        )
        val queuedClose = QueuedCloseDispatcher(StandardTestDispatcher(testScheduler))
        val closeScope = CoroutineScope(SupervisorJob() + queuedClose)
        val endpoint = GroovyTextDocumentService(
            closeScope,
            compilation,
            GroovyTextDocumentServiceOptions(documentProvider = documents, client = { null }),
        )
        try {
            assertTrue(compilation.compile(uri, ORIGINAL).isSuccess)
            val retiredSnapshot = assertNotNull(documents.getSnapshot(uri))

            endpoint.didClose(DidCloseTextDocumentParams(TextDocumentIdentifier(uri.toString())))

            assertNull(documents.getSnapshot(uri), "The actual endpoint must close the old incarnation")
            assertTrue(queuedClose.hasPending, "Actual didClose cleanup must remain queued before reopen")
            val cleanupJobs = closeScope.coroutineContext.job.children.toList()
            assertTrue(cleanupJobs.isNotEmpty(), "The queued cleanup must be actual scope work")
            documents.put(uri, source, 1)
            val reopened = assertNotNull(documents.getSnapshot(uri))
            if (source == ORIGINAL) assertEquals(retiredSnapshot, reopened, "The reopened values must be identical")
            assertNotSame(retiredSnapshot, reopened, "Identical text/version cannot identify a new incarnation")
            assertTrue(compilation.compile(uri, source).isSuccess)
            val currentParse = assertNotNull(compilation.getParseResult(uri))
            val currentSymbols = assertNotNull(compilation.getSymbolStorage(uri))
            val currentSemantic = assertNotNull(compilation.getWorkspaceSymbolIndex()?.getDocument(uri))
            assertCurrentFacts(compilation, uri, source, member)

            queuedClose.release()
            runCurrent()
            cleanupJobs.joinAll()

            assertSame(reopened, documents.getSnapshot(uri))
            assertSame(currentParse, compilation.getParseResult(uri), "Old close must not replace the current parse")
            assertSame(currentSymbols, compilation.getSymbolStorage(uri), "Old close must not erase reopened symbols")
            assertSame(
                currentSemantic,
                compilation.getWorkspaceSymbolIndex()?.getDocument(uri),
                "Old close must not replace reopened semantic facts",
            )
            assertCurrentFacts(compilation, uri, source, member)
        } finally {
            queuedClose.release()
            closeScope.cancel()
            runCurrent()
            compilation.clearCaches()
        }
    }

    private fun assertCurrentFacts(compilation: GroovyCompilationService, uri: URI, source: String, member: String) {
        assertEquals(source, compilation.getCompiledContent(uri))
        assertNotNull(compilation.getParseResult(uri)?.ast)
        val symbols = assertNotNull(compilation.getSymbolStorage(uri)).getSymbols(uri).map { it.name }
        val semantic = assertNotNull(compilation.getWorkspaceSymbolIndex()?.getDocumentSnapshot(uri))
        assertEquals(source, semantic.sourceText)
        val semanticNames = semantic.document.symbols.map { it.name }
        assertContains(symbols, member)
        assertContains(semanticNames, member)
        val other = if (member == "oldMember") "currentMember" else "oldMember"
        assertFalse(other in symbols)
        assertFalse(other in semanticNames)
    }

    /**
     * Hold the endpoint's real launched cleanup until B is published. All released work runs on the
     * same StandardTestDispatcher scheduler, including resumes from the real disk-refresh boundary.
     * Holding dispatch rather than merely avoiding runCurrent also permits legitimate compiler suspension.
     */
    private class QueuedCloseDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
        private val monitor = Any()
        private var held = true
        private val pending = mutableListOf<Pair<CoroutineContext, Runnable>>()

        val hasPending: Boolean get() = synchronized(monitor) { pending.isNotEmpty() }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val queued = synchronized(monitor) {
                if (held) {
                    pending += context to block
                    true
                } else {
                    false
                }
            }
            if (!queued) delegate.dispatch(context, block)
        }

        fun release() {
            val queued = synchronized(monitor) {
                held = false
                pending.toList().also { pending.clear() }
            }
            queued.forEach { (context, block) -> delegate.dispatch(context, block) }
        }
    }

    private companion object {
        const val ORIGINAL = "class Example { String oldMember }"
    }
}
