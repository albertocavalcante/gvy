// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.compilation.WorkspaceManager
import com.github.albertocavalcante.gvy.gls.providers.completion.CompletionProvider
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.gvy.source.DocumentVersion
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import io.mockk.every
import io.mockk.spyk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.codehaus.groovy.ast.ClassNode
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DocumentSymbolAcquisitionTest {
    @Test
    fun `completion retries the original buffer once across startup publication`(@TempDir root: Path) {
        Fixture(source = "String name = 'test'\nname.").use { fixture ->
            val answer = fixture.completion()
            fixture.awaitBarrier()
            fixture.compilation.updateWorkspaceModel(root, emptyList(), listOf(root))
            fixture.release.countDown()
            assertTrue(answer.get(10, TimeUnit.SECONDS).left.any { it.label.startsWith("substring") })
            assertEquals(2, fixture.parses.get())
        }
    }

    @Test
    fun `edit during completion capture keeps only basic suggestions`() {
        val documents = spyk(DocumentProvider())
        Fixture(source = "String name = 'test'\nname.", documents = documents).use { fixture ->
            val edited = AtomicBoolean()
            every { documents.snapshotIdentities() } answers {
                val captured = callOriginal()
                // The next edit lands after the buffer was captured but before dispatch.
                if (edited.compareAndSet(false, true)) {
                    documents.update(fixture.uri, "class Edited {}", DocumentVersion.of(8))
                }
                captured
            }
            val labels = fixture.completion().get(10, TimeUnit.SECONDS).left.map { it.label }
            assertTrue(edited.get())
            assertEquals(CompletionProvider.getBasicCompletions().map { it.label }, labels)
            assertEquals(0, fixture.parses.get())
        }
    }

    @Test
    fun `completion from a closed buffer cannot fall back after a same-text reopen`() {
        Fixture(source = "String name = 'test'\nname.").use { fixture ->
            val answer = fixture.completion()
            fixture.awaitBarrier()
            fixture.documents.remove(fixture.uri)
            fixture.compilation.onClosedSourceChanged(fixture.uri)
            fixture.compilation.onDocumentOpened(fixture.uri)
            fixture.documents.put(fixture.uri, fixture.source, DocumentVersion.of(7))
            fixture.release.countDown()
            assertTrue(answer.get(10, TimeUnit.SECONDS).left.isEmpty())
        }
    }

    @Test
    fun `completion superseded by a buffer edit returns no stale items`() {
        Fixture(source = "String name = 'test'\nname.").use { fixture ->
            val answer = fixture.completion()
            fixture.awaitBarrier()
            fixture.documents.update(fixture.uri, "class Edited {}", DocumentVersion.of(8))
            fixture.release.countDown()
            val labels = answer.get(10, TimeUnit.SECONDS).left.map { it.label }
            assertEquals(CompletionProvider.getBasicCompletions().map { it.label }, labels)
            assertEquals(1, fixture.parses.get())
        }
    }

    @Test
    fun `outline captured after model publication survives startup cache retirement`(@TempDir root: Path) {
        val visible = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val manager = spyk(WorkspaceManager())
        every { manager.updateWorkspaceModel(any(), any(), any(), any()) } answers {
            val changed = callOriginal()
            visible.countDown()
            check(finish.await(15, TimeUnit.SECONDS))
            changed
        }
        Fixture(manager = manager).use { fixture ->
            val update = CompletableFuture.runAsync {
                fixture.compilation.updateWorkspaceModel(root, emptyList(), listOf(root))
            }
            try {
                assertTrue(visible.await(10, TimeUnit.SECONDS))
                val answer = fixture.request()
                fixture.awaitBarrier()
                finish.countDown()
                update.get(10, TimeUnit.SECONDS)
                fixture.release.countDown()
                assertTrue(answer.get(10, TimeUnit.SECONDS).isNotEmpty())
                assertEquals(2, fixture.parses.get())
            } finally {
                finish.countDown()
            }
        }
    }

    @Test
    fun `startup workspace publication retries the unchanged open file`(@TempDir root: Path) {
        Fixture().use { fixture ->
            val answer = fixture.request()
            fixture.awaitBarrier()
            fixture.compilation.updateWorkspaceModel(root, emptyList(), listOf(root))
            fixture.release.countDown()

            assertTrue(answer.get(10, TimeUnit.SECONDS).isNotEmpty())
            assertEquals(2, fixture.parses.get())
        }
    }

    @Test
    fun `workspace publication cannot retry a superseding edit`(@TempDir root: Path) {
        Fixture().use { fixture ->
            val answer = fixture.request()
            fixture.awaitBarrier()
            fixture.documents.update(fixture.uri, "class Edited {}", DocumentVersion.of(8))
            fixture.compilation.updateWorkspaceModel(root, emptyList(), listOf(root))
            fixture.release.countDown()

            assertModified(answer)
            assertEquals(1, fixture.parses.get())
        }
    }

    @Test
    fun `cache retirement after parsing rejects the captured request`() {
        Fixture().use { fixture ->
            val answer = fixture.request()
            fixture.awaitBarrier()
            fixture.compilation.clearCaches()
            fixture.release.countDown()
            assertModified(answer)
        }
    }

    @Test
    fun `reopening the same text and version rejects the captured request`() {
        Fixture().use { fixture ->
            val answer = fixture.request()
            fixture.awaitBarrier()
            fixture.documents.remove(fixture.uri)
            fixture.compilation.onClosedSourceChanged(fixture.uri)
            fixture.compilation.onDocumentOpened(fixture.uri)
            fixture.documents.put(fixture.uri, fixture.source, DocumentVersion.of(7))
            fixture.release.countDown()
            assertModified(answer)
            assertTrue(fixture.request().get(10, TimeUnit.SECONDS).isNotEmpty())
        }
    }

    @Test
    fun `cancelling a request remains cancellation`() {
        Fixture().use { fixture ->
            val answer = fixture.request()
            fixture.awaitBarrier()
            assertTrue(answer.cancel(true))
            fixture.release.countDown()
            assertTrue(answer.isCancelled)
        }
    }

    @Test
    fun `retirement during symbol construction rejects even an empty answer`() {
        Fixture(computing = true, source = "// no symbols\n").use { fixture ->
            val answer = fixture.request()
            fixture.awaitBarrier()
            fixture.compilation.invalidateCache(URI.create("file:///Unseen.groovy"))
            fixture.release.countDown()
            assertModified(answer)
        }
    }

    private fun assertModified(answer: CompletableFuture<*>) {
        val error = assertThrows<ExecutionException> { answer.get(10, TimeUnit.SECONDS) }
        assertEquals(
            ResponseErrorCode.ContentModified.value,
            assertIs<ResponseErrorException>(error.cause).responseError.code,
        )
    }

    private class Fixture(
        manager: WorkspaceManager = WorkspaceManager(),
        private val computing: Boolean = false,
        val source: String = "class Sample { static void main(String[] args) {} }\n",
        val documents: DocumentProvider = DocumentProvider(),
    ) : AutoCloseable {
        val uri = URI.create("file:///Acquisition.groovy")
        val parses = AtomicInteger()
        val release = CountDownLatch(1)
        private val entered = CountDownLatch(1)
        private val first = AtomicBoolean(true)
        private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val compilation = GroovyCompilationService(
            workspaceManager = manager,
            documentProvider = documents,
            workerSessionDecorator = { delegate ->
                object : WorkerSession {
                    override fun parse(request: ParseRequest): ParseResult {
                        parses.incrementAndGet()
                        val parsed = delegate.parse(request)
                        if (!computing && first.compareAndSet(true, false)) {
                            entered.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                        }
                        val model = object : GroovyAstModel by parsed.astModel {
                            override fun getAllClassNodes(): List<ClassNode> {
                                if (computing && Thread.currentThread().stackTrace.any {
                                        it.className.contains("GroovyTextDocumentService\$documentSymbol")
                                    } && first.compareAndSet(true, false)
                                ) {
                                    entered.countDown()
                                    check(release.await(10, TimeUnit.SECONDS))
                                }
                                return parsed.astModel.getAllClassNodes()
                            }
                        }
                        return parsed.copy(astModel = model)
                    }
                }
            },
        )
        private val service = GroovyTextDocumentService(
            scope,
            compilation,
            GroovyTextDocumentServiceOptions(documentProvider = documents),
        )

        init {
            compilation.onDocumentOpened(uri)
            documents.put(uri, source, DocumentVersion.of(7))
        }

        fun request() = service.documentSymbol(DocumentSymbolParams(TextDocumentIdentifier(uri.toString())))

        fun completion() = service.completion(
            CompletionParams(TextDocumentIdentifier("file:////Acquisition.groovy"), Position(1, 5)),
        )

        fun awaitBarrier() {
            assertTrue(entered.await(10, TimeUnit.SECONDS), "request did not reach the worker barrier")
        }

        override fun close() {
            release.countDown()
            scope.cancel()
            compilation.shutdown()
        }
    }
}
