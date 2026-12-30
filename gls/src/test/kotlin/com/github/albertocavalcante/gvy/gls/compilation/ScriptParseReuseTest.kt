// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.ast.symbols.SymbolIndex
import com.github.albertocavalcante.groovyparser.ast.symbols.buildFromVisitor
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverRequestHandler
import com.github.albertocavalcante.gvy.gls.providers.symbols.buildDocumentOutline
import com.github.albertocavalcante.gvy.gls.providers.symbols.flattenOutline
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.services.GroovyTextDocumentService
import com.github.albertocavalcante.gvy.gls.services.GroovyTextDocumentServiceOptions
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.gvy.source.DocumentVersion
import com.github.albertocavalcante.nativeapi.Fallback
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.control.Phases
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ScriptParseReuseTest {
    @TempDir
    lateinit var root: Path

    private val documents = DocumentProvider()
    private val parses = AtomicInteger()
    private val service = GroovyCompilationService(
        documentProvider = documents,
        workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    parses.incrementAndGet()
                    return delegate.parse(request)
                }
            }
        },
    )
    private val uri = URI.create("file:///Pipeline.groovy")
    private val text = "def greet(String name) { name }\ngreet('world')"

    @AfterEach
    fun close(): Unit = service.shutdown()

    @Test
    fun `unchanged native hover and compilation reuse the canonical script`(): Unit = runBlocking {
        val first = compileScript()
        val params = HoverParams(TextDocumentIdentifier(uri.toString()), Position(1, 2))
        val handler = HoverRequestHandler(service, documents)
        repeat(2) {
            service.compile(uri, text)
            assertNotNull(handler.getHover(params))
        }
        assertEquals(1, parses.get())
        assertEquals(1L, service.compilationStats().parseDispatches)
        assertSame(first, service.getCompiledSnapshot(uri)?.parseResult)
    }

    @Test
    fun `validated access preserves the semantic phase but editing replaces the parse`(): Unit = runBlocking {
        val first = compileScript()
        assertSame(first, service.getValidParseResult(uri))
        assertEquals(1, parses.get())

        val edited = text.replace("world", "team")
        documents.put(uri, edited)
        service.compile(uri, edited)
        assertEquals(2, parses.get())
        assertNotSame(first, assertNotNull(service.getCompiledSnapshot(uri)).parseResult)
    }

    @Test
    fun `canonical script with stubs and an excluded source is reused without losing evidence`(): Unit = runBlocking {
        val (scriptUri, source, broken) = prepareDegradedScript()
        val initial = parses.get()
        val first = assertNotNull(service.getCompiledSnapshot(scriptUri)).parseResult
        assertEquals(Phases.CANONICALIZATION, first.outcome.achievedPhase)
        assertEquals(null, first.outcome.fallback)
        assertTrue(first.outcome.stubbedClasses.any { it.endsWith("Widget") })
        assertTrue(first.outcome.excludedSources.any { it.source.contains(broken.fileName.toString()) })
        val diagnostics = first.diagnostics
        val outcome = first.outcome
        val handler = HoverRequestHandler(service, documents)
        val params = HoverParams(TextDocumentIdentifier(scriptUri.toString()), Position(2, 2))

        repeat(2) {
            service.compile(scriptUri, source)
            assertNotNull(handler.getHover(params))
            assertSame(first, service.getValidParseResult(scriptUri))
        }

        assertEquals(initial, parses.get(), "unchanged degraded script must reuse its parse")
        assertEquals(diagnostics, first.diagnostics)
        assertEquals(outcome, first.outcome)
    }

    @Test
    fun `verified open script serves hierarchical and flat outline without another dispatch`(): Unit = runBlocking {
        val (scriptUri, source) = prepareDegradedScript()
        val parsed = assertNotNull(service.getCompiledSnapshot(scriptUri)).parseResult
        val expected = buildDocumentOutline(
            SymbolIndex().buildFromVisitor(parsed.astModel).getSymbols(scriptUri),
            TextIndex(source),
        )
        assertTrue(expected.any { it.name == "greet" })
        val initial = service.compilationStats().parseDispatches
        val textService = GroovyTextDocumentService(
            this,
            service,
            GroovyTextDocumentServiceOptions(documentProvider = documents),
        )
        val params = DocumentSymbolParams(TextDocumentIdentifier(scriptUri.toString()))
        textService.updateHierarchicalDocumentSymbolSupport(true)
        val hierarchical = textService.documentSymbol(params).await().map { it.right }
        textService.updateHierarchicalDocumentSymbolSupport(false)
        val flat = textService.documentSymbol(params).await().map { it.left }

        assertEquals(expected, hierarchical)
        assertEquals(flattenOutline(scriptUri.toString(), expected), flat)
        hierarchical.first().name = "mutated"
        hierarchical.first().range.start.line = 999
        textService.updateHierarchicalDocumentSymbolSupport(true)
        assertEquals(expected, textService.documentSymbol(params).await().map { it.right })
        assertEquals(initial, service.compilationStats().parseDispatches)
    }

    @Test
    fun `detached outline isolates nested mutations and declines deep trees`() {
        fun symbol(name: String) = DocumentSymbol(
            name,
            SymbolKind.Class,
            Range(Position(0, 0), Position(1, 0)),
            Range(Position(0, 0), Position(0, 1)),
        )
        val parent = symbol("parent")
        parent.children = listOf(symbol("child"))
        val outline = assertNotNull(CanonicalScriptOutline.from(listOf(parent)))
        val first = outline.materialize().single()
        first.children.single().name = "changed"
        first.children.single().selectionRange.start.character = 99
        val fresh = outline.materialize().single()
        assertEquals("child", fresh.children.single().name)
        assertEquals(0, fresh.children.single().selectionRange.start.character)

        var deep = symbol("leaf")
        repeat(80) {
            val next = symbol("level")
            next.children = listOf(deep)
            deep = next
        }
        assertNull(CanonicalScriptOutline.from(listOf(deep)))
    }

    @Test
    fun `changed companion cannot use the previous verified script outline`(): Unit = runBlocking {
        val (scriptUri, _, broken) = prepareDegradedScript()
        val initial = service.compilationStats().parseDispatches
        Files.writeString(broken, "class Broken {}")
        val textService = GroovyTextDocumentService(
            this,
            service,
            GroovyTextDocumentServiceOptions(documentProvider = documents),
        )
        textService.updateHierarchicalDocumentSymbolSupport(true)

        val items = textService.documentSymbol(
            DocumentSymbolParams(TextDocumentIdentifier(scriptUri.toString())),
        ).await()

        assertTrue(items.any { it.right?.name == "greet" })
        assertTrue(service.compilationStats().parseDispatches > initial, "stale evidence must cause fresh acquisition")
    }

    @Test
    fun `a legacy cache entry without the producer proof is not used as a verified outline`(): Unit = runBlocking {
        val (scriptUri, source) = prepareDegradedScript()
        val parsed = assertNotNull(service.getCompiledSnapshot(scriptUri)).parseResult
        val cache = service.compilationCacheService
        val fingerprint = service.workspaceManager.fingerprintFor(scriptUri)
        assertTrue(cache.publish(cache.ownership.begin(scriptUri), source, parsed, fingerprint))
        val initial = service.compilationStats().parseDispatches
        val textService = GroovyTextDocumentService(
            this,
            service,
            GroovyTextDocumentServiceOptions(documentProvider = documents),
        )
        textService.updateHierarchicalDocumentSymbolSupport(true)

        val items = textService.documentSymbol(
            DocumentSymbolParams(TextDocumentIdentifier(scriptUri.toString())),
        ).await()

        assertTrue(items.any { it.right?.name == "greet" })
        assertTrue(service.compilationStats().parseDispatches > initial, "legacy cache has no proof for reuse")
    }

    @Test
    fun `verified outline rejects an edit during rendering`(): Unit = runBlocking {
        val (scriptUri, source) = prepareDegradedScript()
        val captured = service.captureSnapshotSource(scriptUri)
        val initial = service.compilationStats().parseDispatches

        val outcome = service.querySymbolsWithStartupRetry(
            captured,
            Phases.CANONICALIZATION,
            ParseMode.WORKSPACE,
            verifiedQuery = {
                documents.put(scriptUri, "$source\n// changed")
                "stale"
            },
            query = { error("verified path should have been selected") },
        )

        assertEquals(SnapshotQuery.Stale, outcome)
        assertEquals(initial, service.compilationStats().parseDispatches)
    }

    @Test
    fun `verified outline rejects a replaced cache entry during rendering`(): Unit = runBlocking {
        val (scriptUri, source) = prepareDegradedScript()
        val captured = service.captureSnapshotSource(scriptUri)
        val parsed = assertNotNull(service.getCompiledSnapshot(scriptUri)).parseResult
        val cache = service.compilationCacheService
        val initial = service.compilationStats().parseDispatches

        val outcome = service.querySymbolsWithStartupRetry(
            captured,
            Phases.CANONICALIZATION,
            ParseMode.WORKSPACE,
            verifiedQuery = {
                val fingerprint = service.workspaceManager.fingerprintFor(scriptUri)
                assertTrue(cache.publish(cache.ownership.begin(scriptUri), source, parsed, fingerprint))
                "stale"
            },
            query = { error("verified path should have been selected") },
        )

        assertEquals(SnapshotQuery.Stale, outcome)
        assertEquals(initial, service.compilationStats().parseDispatches)
    }

    @Test
    fun `cancellation during verified outline rendering remains cancellation`(): Unit = runBlocking {
        val (scriptUri) = prepareDegradedScript()
        val captured = service.captureSnapshotSource(scriptUri)
        val work = async(start = CoroutineStart.UNDISPATCHED) {
            service.querySymbolsWithStartupRetry(
                captured,
                Phases.CANONICALIZATION,
                ParseMode.WORKSPACE,
                verifiedQuery = {
                    currentCoroutineContext().cancel()
                    "cancelled"
                },
                query = { error("verified path should have been selected") },
            )
        }
        assertFailsWith<CancellationException> { work.await() }
    }

    @Test
    fun `a captured outline cannot attach to a same text reopened buffer`(): Unit = runBlocking {
        val (scriptUri, source) = prepareDegradedScript()
        val captured = service.captureSnapshotSource(scriptUri)
        val initial = service.compilationStats().parseDispatches
        documents.remove(scriptUri)
        service.onDocumentOpened(scriptUri)
        documents.put(scriptUri, source, DocumentVersion.of(1))

        val outcome = service.querySymbolsWithStartupRetry(captured, Phases.CANONICALIZATION, ParseMode.WORKSPACE) {
            error("a reopened buffer must not run the old query")
        }

        assertEquals(SnapshotQuery.Stale, outcome)
        assertEquals(initial, service.compilationStats().parseDispatches)
    }

    @Test
    fun `unrelated Java and class files permit reuse but changes retire the proof`(): Unit = runBlocking {
        val java = Files.writeString(root.resolve("Other.java"), "class Other {}")
        val binary = Files.write(root.resolve("Existing.class"), byteArrayOf(1, 2, 3))
        val (scriptUri, source) = prepareDegradedScript()
        val initial = parses.get()

        service.compile(scriptUri, source)
        assertEquals(initial, parses.get(), "unrelated observed source-root artifacts should not disable reuse")

        Files.writeString(java, "class Other { int changed; }")
        service.compile(scriptUri, source)
        val afterJava = parses.get()
        assertTrue(afterJava > initial)
        Files.write(binary, byteArrayOf(4, 5, 6))
        service.compile(scriptUri, source)
        assertTrue(parses.get() > afterJava, "a changed class resource must retire the proof")
    }

    @Test
    fun `touching a stub directory preserves reuse but changing its bytes retires it`(@TempDir stubs: Path): Unit =
        runBlocking {
            val file = Files.writeString(stubs.resolve("Library.groovy"), "class Library { int x }")
            val before = Files.getLastModifiedTime(file)
            val (scriptUri, source) = prepareDegradedScript(listOf(stubs))
            val initial = parses.get()

            // The Jenkins stub set uses its directory timestamp for eviction.
            val recent = FileTime.fromMillis(before.toMillis() + 60_000L)
            Files.setLastModifiedTime(stubs, recent)
            service.compile(scriptUri, source)
            assertEquals(initial, parses.get(), "a cache touch must not recompile the script")

            Files.writeString(file, "class Library { int y }")
            Files.setLastModifiedTime(file, before)
            Files.setLastModifiedTime(stubs, recent)
            service.compile(scriptUri, source)
            assertTrue(parses.get() > initial, "same-size, same-timestamp replacements must invalidate the proof")
        }

    @Test
    fun `a blocked filesystem observation cannot hold the request or queue more proof work`() {
        val io = WorkspaceReadBudget(timeoutMillis = 500, permits = 1)
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        try {
            val result = io.read({}) {
                entered.countDown()
                try {
                    // Simulate an uninterruptible blocking OS call (e.g., hung NFS open/stat) so
                    // WorkspaceReadBudget's FutureTask.cancel(true) does not exit the latch early.
                    awaitUninterruptibly(release, 5, TimeUnit.SECONDS)
                } finally {
                    finished.countDown()
                }
            }
            assertNull(result, "the caller should stop waiting even if a file open cannot be interrupted")
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertNull(io.read({}) { true }, "abandoned I/O must keep its permit until it exits")
        } finally {
            release.countDown()
        }
        assertTrue(finished.await(2, TimeUnit.SECONDS))
    }

    private fun awaitUninterruptibly(latch: CountDownLatch, timeout: Long, unit: TimeUnit) {
        val deadlineNanos = System.nanoTime() + unit.toNanos(timeout)
        var interrupted = false
        try {
            var waiting = true
            var remainingNanos = deadlineNanos - System.nanoTime()
            while (waiting && remainingNanos > 0L) {
                if (awaitInterruptibly(latch, remainingNanos)) {
                    waiting = false
                } else {
                    interrupted = true
                    remainingNanos = deadlineNanos - System.nanoTime()
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun awaitInterruptibly(latch: CountDownLatch, nanos: Long): Boolean = try {
        latch.await(nanos, TimeUnit.NANOSECONDS)
        true
    } catch (_: InterruptedException) {
        false
    }

    @Test
    fun `a stalled source read never falls through to a wide parse of the same inputs`() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val facts = InteractiveSourceFacts { _, _, _ ->
            started.countDown()
            try {
                release.await(10, TimeUnit.SECONDS)
                "class Companion {}"
            } finally {
                finished.countDown()
            }
        }
        val target = root.resolve("Target.groovy")
        val request = ParseRequest(
            uri = target.toUri(),
            content = "class Target {}",
            workspaceSources = listOf(root.resolve("Companion.groovy")),
        )
        val worker = object : WorkerSession {
            override fun parse(request: ParseRequest): ParseResult = error("stalled input must not reach the compiler")
        }
        try {
            assertFailsWith<IOException> { facts.parse(request, worker) }
            assertTrue(started.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
        assertTrue(finished.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun `source replaced between inventory and read is rejected before opening`() {
        val path = Files.writeString(root.resolve("Companion.groovy"), "class Companion {}")
        val previous = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java)
        Files.delete(path)
        Files.createDirectory(path)
        assertFalse(sameRegularFile(path, previous))
        val request = ParseRequest(
            uri = root.resolve("Target.groovy").toUri(),
            content = "class Target {}",
            workspaceSources = listOf(path),
        )
        val worker = object : WorkerSession {
            override fun parse(request: ParseRequest): ParseResult = error("rejected input must not reach the compiler")
        }
        assertFailsWith<IOException> { InteractiveSourceFacts().parse(request, worker) }
    }

    @Test
    fun `validated access never reparses a stale buffer after an unsaved edit`(): Unit = runBlocking {
        val (scriptUri, source) = prepareDegradedScript()
        val initial = parses.get()
        val edited = source.replace("greet(null)", "greet(new Widget())")
        documents.put(scriptUri, edited)

        assertNull(service.getValidParseResult(scriptUri), "the previous source must not be returned")
        assertEquals(initial, parses.get(), "stale cached text must not be compiled")

        service.compile(scriptUri, edited)
        val current = assertNotNull(service.getCompiledSnapshot(scriptUri))
        assertEquals(edited, current.sourceText)
        assertTrue(parses.get() > initial)
    }

    @Test
    fun `repairing an excluded source without a watcher invalidates a degraded script`(): Unit = runBlocking {
        val (scriptUri, source, broken) = prepareDegradedScript()
        val initial = parses.get()
        val first = assertNotNull(service.getCompiledSnapshot(scriptUri)).parseResult
        Files.writeString(broken, "class Broken {}")

        service.compile(scriptUri, source)

        val refreshed = assertNotNull(service.getCompiledSnapshot(scriptUri)).parseResult
        assertTrue(parses.get() > initial)
        assertNotSame(first, refreshed)
        assertTrue(refreshed.outcome.excludedSources.none { it.source.contains(broken.fileName.toString()) })
    }

    @Test
    fun `a missing stubbed class appearing without a watcher forces a fresh compile`(): Unit = runBlocking {
        val (scriptUri, source) = prepareDegradedScript()
        val initial = parses.get()
        val first = assertNotNull(service.getCompiledSnapshot(scriptUri)).parseResult
        val packageDir = Files.createDirectories(root.resolve("missing"))
        Files.writeString(packageDir.resolve("Widget.groovy"), "package missing\nclass Widget {}")

        service.compile(scriptUri, source)

        val refreshed = assertNotNull(service.getCompiledSnapshot(scriptUri)).parseResult
        assertTrue(parses.get() > initial)
        assertNotSame(first, refreshed)
        assertTrue(refreshed.outcome.stubbedClasses.none { it.endsWith("Widget") })
    }

    @Test
    fun `actual fallback and truncated lookup remain suspicious even at canonical phase`(): Unit = runBlocking {
        val first = compileScript()
        val accessor = service.parseResultAccessor
        val fallback = first.copy(outcome = first.outcome.copy(fallback = Fallback.SCRIPT_FALLBACK))
        val earlier = first.copy(outcome = first.outcome.copy(achievedPhase = Phases.CONVERSION))
        val truncated = first.copy(outcome = first.outcome.copy(unlocatedClasses = listOf("private.Missing")))
        val conversionOnly = first.copy(
            outcome = first.outcome.copy(
                requestedPhase = Phases.CONVERSION,
                achievedPhase = Phases.CONVERSION,
                stubbedClasses = listOf("missing.Widget"),
            ),
        )

        assertTrue(accessor.isSuspiciousScript(uri, fallback))
        assertTrue(accessor.isSuspiciousScript(uri, earlier))
        assertTrue(accessor.isSuspiciousScript(uri, truncated))
        assertTrue(accessor.isSuspiciousScript(uri, conversionOnly))
    }

    private suspend fun prepareDegradedScript(classpath: List<Path> = emptyList()): Triple<URI, String, Path> {
        val source = "import missing.Widget\ndef greet(Widget name) { name }\ngreet(null)"
        val script = Files.writeString(root.resolve("Pipeline.groovy"), source)
        val broken = Files.writeString(root.resolve("Broken.groovy"), "class Broken { void bad( }")
        service.updateWorkspaceModel(root, classpath, listOf(root))
        val scriptUri = script.toUri()
        service.onDocumentOpened(scriptUri)
        documents.put(scriptUri, source)
        service.compile(scriptUri, source)
        return Triple(scriptUri, source, broken)
    }

    private suspend fun compileScript(): ParseResult {
        documents.put(uri, text)
        service.compile(uri, text)
        val parsed = assertNotNull(service.getCompiledSnapshot(uri)).parseResult
        assertEquals("Pipeline", assertNotNull(parsed.ast).classes.single().name)
        assertFalse(parsed.outcome.isDegraded)
        assertEquals(Phases.CANONICALIZATION, parsed.outcome.achievedPhase)
        return parsed
    }
}
