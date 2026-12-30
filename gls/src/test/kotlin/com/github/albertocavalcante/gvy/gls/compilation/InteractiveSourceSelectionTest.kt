// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.worker.InProcessWorkerSession
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.gvy.source.DocumentVersion
import com.github.albertocavalcante.nativeapi.Fallback
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import com.github.albertocavalcante.nativeapi.ParserDiagnostic
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InteractiveSourceSelectionTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `normal and transient requests select from their actual text`(): Unit = runBlocking {
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target {}")
        val first = Files.writeString(root.resolve("First.groovy"), "class First {}")
        val second = Files.writeString(root.resolve("Second.groovy"), "class Second {}")
        val unrelated = Files.writeString(root.resolve("Unrelated.groovy"), "class Unrelated {}")
        val documents = DocumentProvider()
        val selections = Collections.synchronizedList(mutableListOf<List<Path>>())
        val observe = AtomicBoolean(false)
        val service = GroovyCompilationService(documentProvider = documents, workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    if (observe.get() && request.uri == target.toUri() &&
                        request.compilePhase > Phases.CONVERSION
                    ) {
                        selections.add(request.workspaceSources)
                    }
                    return delegate.parse(request)
                }
            }
        })
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            service.getWorkspaceCompiler().compileWorkspace()
            service.onDocumentOpened(target.toUri())
            documents.put(target.toUri(), "class Target { First value }", DocumentVersion.of(1))
            observe.set(true)

            service.acquireSnapshot(target.toUri())
            service.compileTransient(target.toUri(), "class Target { Second value }")

            assertTrue(first in selections[0])
            assertFalse(second in selections[0])
            assertTrue(second in selections[1])
            assertFalse(first in selections[1])
            assertTrue(selections.none { unrelated in it })
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `an unsaved renamed dependency contributes its own dependencies`(): Unit = runBlocking {
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target { Renamed value }")
        val dependency = Files.writeString(root.resolve("Old.groovy"), "class Old {}")
        val helper = Files.writeString(root.resolve("Helper.groovy"), "class Helper {}")
        val unrelated = Files.writeString(root.resolve("Unrelated.groovy"), "class Unrelated {}")
        val documents = DocumentProvider()
        val requests = Collections.synchronizedList(mutableListOf<ParseRequest>())
        val observe = AtomicBoolean(false)
        val service = GroovyCompilationService(documentProvider = documents, workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    if (observe.get() && request.uri == target.toUri() && request.compilePhase > Phases.CONVERSION) {
                        requests.add(request)
                    }
                    return delegate.parse(request)
                }
            }
        })
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            service.getWorkspaceCompiler().compileWorkspace()
            service.onDocumentOpened(dependency.toUri())
            documents.put(dependency.toUri(), "class Renamed { Helper value }", DocumentVersion.of(1))
            service.onDocumentOpened(target.toUri())
            documents.put(target.toUri(), "class Target { Renamed value }", DocumentVersion.of(1))
            observe.set(true)

            service.acquireSnapshot(target.toUri())

            assertTrue(requests.single().openSources[dependency.toUri()] == "class Renamed { Helper value }")
            assertTrue(helper in requests.single().workspaceSources)
            assertFalse(unrelated in requests.single().workspaceSources)
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `a broken closed source is excluded without retrying an unrelated target`(): Unit = runBlocking {
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target {}")
        val broken = Files.writeString(root.resolve("Broken.groovy"), "class Broken { void bad( }")
        val requests = Collections.synchronizedList(mutableListOf<ParseRequest>())
        val service = GroovyCompilationService(workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    if (request.uri == target.toUri() && request.compilePhase > Phases.CONVERSION) requests.add(request)
                    return delegate.parse(request)
                }
            }
        })
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            val result = service.compileTransient(target.toUri(), "class Target {}")
            try {
                assertTrue(broken in requests.single().excludedSources)
                assertFalse(broken in requests.single().workspaceSources)
                assertNotNull(result.ast)
                assertTrue(result.isSuccessful)
                assertEquals(1L, assertNotNull(result.compilationWork).compilerAttempts)
                assertTrue(result.outcome.isDegraded)
                val excluded = result.outcome.excludedSources.single()
                assertEquals(broken.toString(), excluded.source)
                assertTrue(excluded.reason.isNotBlank())
            } finally {
                result.compilationUnit.classLoader.close()
            }
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `a broken open buffer still widens to the original workspace`(): Unit = runBlocking {
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target {}")
        val companion = Files.writeString(root.resolve("Companion.groovy"), "class Companion {}")
        val documents = DocumentProvider()
        val requests = Collections.synchronizedList(mutableListOf<ParseRequest>())
        val service = GroovyCompilationService(documentProvider = documents, workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    if (request.uri == target.toUri() && request.compilePhase > Phases.CONVERSION) requests.add(request)
                    return delegate.parse(request)
                }
            }
        })
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            service.onDocumentOpened(companion.toUri())
            documents.put(companion.toUri(), "class Companion { void bad( }", DocumentVersion.of(1))
            val result = service.compileTransient(target.toUri(), "class Target {}")
            try {
                assertTrue(companion in requests.single().workspaceSources)
                assertTrue(companion.toUri() in requests.single().openSources)
                assertFalse(companion in requests.single().excludedSources)
            } finally {
                result.compilationUnit.classLoader.close()
            }
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `a missing workspace file still widens selection`(): Unit = runBlocking {
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target {}")
        val missing = Files.writeString(root.resolve("Missing.groovy"), "class Missing {}")
        val requests = Collections.synchronizedList(mutableListOf<ParseRequest>())
        val service = GroovyCompilationService(workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    if (request.uri == target.toUri() && request.compilePhase > Phases.CONVERSION) requests.add(request)
                    return delegate.parse(request)
                }
            }
        })
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            Files.delete(missing)
            val result = service.compileTransient(target.toUri(), "class Target {}")
            try {
                assertTrue(missing in requests.single().workspaceSources)
                assertFalse(missing in requests.single().excludedSources)
            } finally {
                result.compilationUnit.classLoader.close()
            }
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `repeated transient requests reuse successful declaration facts`(): Unit = runBlocking {
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target { Helper value }")
        val helper = Files.writeString(root.resolve("Helper.groovy"), "class Helper {}")
        val conversions = AtomicInteger()
        val service = GroovyCompilationService(workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    if (request.compilePhase == Phases.CONVERSION) conversions.incrementAndGet()
                    return delegate.parse(request)
                }
            }
        })
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            service.compileTransient(target.toUri(), "class Target { Helper value }")
            val first = conversions.get()
            assertTrue(first > 0)

            service.compileTransient(target.toUri(), "class Target { Helper value }")

            assertTrue(conversions.get() == first)

            Files.writeString(helper, "class Helper { int value }")
            service.compileTransient(target.toUri(), "class Target { Helper value }")
            assertTrue(conversions.get() > first)
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `late disk result cannot evict the new worker's declarations`() {
        val target = root.resolve("Target.groovy")
        val helper = Files.writeString(root.resolve("Helper.groovy"), "class Helper {}")
        val facts = InteractiveSourceFacts()
        val parser = GroovyParserFacade()
        val previous = WorkerSessionManager(InProcessWorkerSession(parser)) { error("unused") }
        val old = facts.captureWorker(previous)
        val selected = WorkerSessionManager(InProcessWorkerSession(parser)) { error("unused") }
        val request = ParseRequest(
            uri = target.toUri(),
            content = "class Target { Helper value }",
            parseMode = ParseMode.WORKSPACE,
            workspaceSources = listOf(target, helper),
        )
        val text = Files.readString(helper)
        val delayed = old.parse(ParseRequest(uri = helper.toUri(), content = text))
        try {
            facts.parse(request, facts.captureWorker(selected)).compilationUnit.classLoader.close()
            val warm = selected.stats().parseDispatches
            assertTrue(warm > 1)
            facts.seed(helper, contentHash(text), old, delayed, text)
            facts.parse(request, facts.captureWorker(selected)).compilationUnit.classLoader.close()
            assertEquals(warm + 1, selected.stats().parseDispatches)
        } finally {
            delayed.compilationUnit.classLoader.close()
        }
    }

    @Test
    fun `a cold medium workspace does not start hundreds of companion conversions`(): Unit = runBlocking {
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target {}")
        val companions = (1..65).map { Files.writeString(root.resolve("C$it.groovy"), "class C$it {}") }
        val requests = Collections.synchronizedList(mutableListOf<ParseRequest>())
        val service = GroovyCompilationService(workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    requests.add(request)
                    return delegate.parse(request)
                }
            }
        })
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            val result = service.compileTransient(target.toUri(), "class Target {}")
            try {
                assertTrue(requests.single().workspaceSources.containsAll(companions))
            } finally {
                result.compilationUnit.classLoader.close()
            }
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `indexed workspace finds differently named transitive declarations without reparsing companions`(): Unit =
        runBlocking {
            val targetText = "class Target { Companion value }"
            val target = Files.writeString(root.resolve("Target.groovy"), targetText)
            val companion = Files.writeString(root.resolve("Companion.groovy"), "class Companion { Helper helper }")
            val helper = Files.writeString(root.resolve("OtherName.groovy"), "class Helper {}")
            val unrelated = (0 until 422).map { number ->
                Files.writeString(root.resolve("Unused$number.groovy"), "class Unused$number {}")
            }
            val conversions = AtomicInteger()
            val requests = Collections.synchronizedList(mutableListOf<ParseRequest>())
            val service = GroovyCompilationService(workerSessionDecorator = { delegate ->
                object : WorkerSession {
                    override fun parse(request: ParseRequest): ParseResult {
                        if (request.compilePhase == Phases.CONVERSION && request.uri != target.toUri()) {
                            conversions.incrementAndGet()
                        }
                        if (request.uri == target.toUri() && request.compilePhase > Phases.CONVERSION) {
                            requests.add(request)
                        }
                        return delegate.parse(request)
                    }
                }
            })
            try {
                service.updateWorkspaceModel(root, emptyList(), listOf(root))
                val sources = unrelated + listOf(target, companion, helper)
                service.indexAllWorkspaceSources(sources.map { it.toUri() })
                sources.forEach { path ->
                    val digest = contentHash(Files.readString(path))
                    val indexed = service.symbolIndexingService.classesIn(path.toUri(), digest)
                    assertTrue(!indexed.isNullOrEmpty(), "missing current indexed declarations for $path")
                }
                val indexedConversions = conversions.get()
                val result = service.compileTransient(target.toUri(), targetText)
                try {
                    val selection = requests.single().workspaceSources
                    assertTrue(companion in selection)
                    assertTrue(helper in selection)
                    assertTrue(unrelated.none { it in selection })
                    assertEquals(indexedConversions, conversions.get(), "indexed companions must not be reparsed")
                    val targetClass = assertNotNull(result.ast).classes.single { it.nameWithoutPackage == "Target" }
                    val resolvedCompanion = targetClass.getField("value").type.redirect()
                    assertEquals("Companion", resolvedCompanion.nameWithoutPackage)
                    val resolvedHelper = resolvedCompanion.getField("helper").type.redirect()
                    assertEquals("Helper", resolvedHelper.nameWithoutPackage)
                    assertTrue(resolvedHelper.module?.context?.name.orEmpty().contains("OtherName.groovy"))
                    assertTrue(result.outcome.stubbedClasses.isEmpty())
                } finally {
                    result.compilationUnit.classLoader.close()
                }
            } finally {
                service.shutdown()
            }
        }

    @Test
    fun `closed source changes win before watcher delivery`(): Unit = runBlocking {
        val targetText = "class Target { Fresh value }"
        val target = Files.writeString(root.resolve("Target.groovy"), targetText)
        val changed = Files.writeString(root.resolve("Container.groovy"), "class Before {}")
        val helper = Files.writeString(root.resolve("OtherName.groovy"), "class Helper {}")
        val unrelated = Files.writeString(root.resolve("Unrelated.groovy"), "class Unrelated {}")
        val requests = Collections.synchronizedList(mutableListOf<ParseRequest>())
        val service = GroovyCompilationService(workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    if (request.uri == target.toUri() && request.compilePhase > Phases.CONVERSION) requests.add(request)
                    return delegate.parse(request)
                }
            }
        })
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            service.indexAllWorkspaceSources(listOf(target, changed, helper, unrelated).map { it.toUri() })
            Files.writeString(changed, "class Fresh { Helper helper }")
            val newDigest = contentHash(Files.readString(changed))
            assertTrue(
                service.symbolIndexingService.classesIn(changed.toUri(), newDigest) == null,
                "the indexed declarations must still describe the old digest",
            )
            val result = service.compileTransient(target.toUri(), targetText)
            try {
                val selection = requests.single().workspaceSources
                assertTrue(changed in selection)
                assertTrue(helper in selection)
                assertFalse(unrelated in selection)
                val targetClass = assertNotNull(result.ast).classes.single { it.nameWithoutPackage == "Target" }
                val fresh = targetClass.getField("value").type.redirect()
                assertEquals("Fresh", fresh.nameWithoutPackage)
                assertTrue(fresh.module?.context?.name.orEmpty().contains("Container.groovy"))
                assertEquals("Helper", fresh.getField("helper").type.redirect().nameWithoutPackage)
                assertTrue(result.outcome.stubbedClasses.isEmpty())
            } finally {
                result.compilationUnit.classLoader.close()
            }
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `unsaved method constructor and alias agree with a full workspace compile`(): Unit = runBlocking {
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target {}")
        val helper = Files.writeString(root.resolve("Helper.groovy"), "package p\nclass Helper {}")
        val unrelated = Files.writeString(root.resolve("Unrelated.groovy"), "class Unrelated {}")
        val documents = DocumentProvider()
        val observed = Collections.synchronizedList(mutableListOf<Pair<ConstructorFact, ConstructorFact>>())
        val service = GroovyCompilationService(documentProvider = documents, workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    val selected = delegate.parse(request)
                    if (request.uri == target.toUri() && request.compilePhase > Phases.CONVERSION) {
                        val full = delegate.parse(request.copy(workspaceSources = listOf(target, helper, unrelated)))
                        try {
                            observed.add(constructorFact(selected) to constructorFact(full))
                        } finally {
                            full.compilationUnit.classLoader.close()
                        }
                    }
                    return selected
                }
            }
        })
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            val text = "import p.Helper as Alias\nclass Target { def make() { new Alias() } }"
            service.onDocumentOpened(target.toUri())
            documents.put(target.toUri(), text, DocumentVersion.of(1))

            service.acquireSnapshot(target.toUri())

            val (selected, full) = observed.single()
            assertEquals(full, selected)
            assertEquals("p.Helper", selected.typeName)
            val sourceUri = if (selected.sourceName.startsWith("file:")) {
                URI.create(selected.sourceName)
            } else {
                Path.of(selected.sourceName).toUri()
            }
            assertEquals(helper.toUri(), sourceUri)
            assertEquals(2, selected.declarationLine)
            assertEquals(2, selected.callLine)
            assertTrue(selected.stubbedClasses.isEmpty())
        } finally {
            service.shutdown()
        }
    }

    private data class ConstructorFact(
        val typeName: String,
        val sourceName: String,
        val declarationLine: Int,
        val callLine: Int,
        val diagnostics: List<ParserDiagnostic>,
        val stubbedClasses: List<String>,
        val fallback: Fallback?,
    )

    private fun constructorFact(result: ParseResult): ConstructorFact {
        val target = assertNotNull(result.ast).classes.first { it.nameWithoutPackage == "Target" }
        var call: ConstructorCallExpression? = null
        target.methods.first { it.name == "make" }.code.visit(object : CodeVisitorSupport() {
            override fun visitConstructorCallExpression(expression: ConstructorCallExpression) {
                call = expression
                super.visitConstructorCallExpression(expression)
            }
        })
        val expression = assertNotNull(call)
        val declaration = expression.type.redirect()
        return ConstructorFact(
            declaration.name,
            declaration.module?.context?.name.orEmpty(),
            declaration.lineNumber,
            expression.lineNumber,
            result.diagnostics,
            result.outcome.stubbedClasses,
            result.outcome.fallback,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `cold interactive selection waits for disk facts and avoids wide compile`(): Unit = runTest {
        val text = "class Target { Helper field }"
        val target = Files.writeString(root.resolve("Target.groovy"), text)
        val helper = Files.writeString(root.resolve("Other.groovy"), "class Helper {}")
        val unrelated = (1..65).map { Files.writeString(root.resolve("C$it.groovy"), "class C$it {}") }
        val documents = DocumentProvider()
        val requests = Collections.synchronizedList(mutableListOf<ParseRequest>())
        val service = GroovyCompilationService(
            ioDispatcher = StandardTestDispatcher(testScheduler),
            documentProvider = documents,
            workerSessionDecorator = { delegate ->
                object : WorkerSession {
                    override fun parse(request: ParseRequest): ParseResult {
                        if (request.uri == target.toUri() && request.compilePhase > Phases.CONVERSION) {
                            requests.add(request)
                        }
                        return delegate.parse(request)
                    }
                }
            },
        )
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            service.onDocumentOpened(target.toUri())
            documents.put(target.toUri(), text, DocumentVersion.of(1))
            val index = service.armColdIndex()
            val foreground = async { service.acquireSnapshot(target.toUri()) }
            runCurrent()
            assertFalse(foreground.isCompleted)
            assertTrue(requests.isEmpty(), "target compile must wait before source selection")

            val indexing = async { service.indexAllWorkspaceSources((unrelated + helper).map { it.toUri() }) }
            runCurrent()
            indexing.await()
            index.finish()
            runCurrent()

            assertNotNull(foreground.await())
            assertEquals(listOf(helper), requests.single().workspaceSources)
        } finally {
            service.shutdown()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `progressing cold index avoids wide compile after ten seconds`(): Unit = runTest {
        val text = "class Target { Helper field }"
        val target = Files.writeString(root.resolve("Target.groovy"), text)
        val helper = Files.writeString(root.resolve("Other.groovy"), "class Helper { String value }")
        val unrelated = (1..67).map { Files.writeString(root.resolve("C$it.groovy"), "class C$it {}") }
        val documents = DocumentProvider()
        val requests = Collections.synchronizedList(mutableListOf<ParseRequest>())
        val service = GroovyCompilationService(
            ioDispatcher = StandardTestDispatcher(testScheduler),
            documentProvider = documents,
            workerSessionDecorator = { delegate ->
                object : WorkerSession {
                    override fun parse(request: ParseRequest): ParseResult {
                        if (request.uri == target.toUri() && request.compilePhase > Phases.CONVERSION) {
                            requests.add(request)
                        }
                        return delegate.parse(request)
                    }
                }
            },
        )
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            service.onDocumentOpened(target.toUri())
            documents.put(target.toUri(), text, DocumentVersion.of(1))
            val index = service.armColdIndex()
            val foreground = async { service.acquireSnapshot(target.toUri()) }
            runCurrent()
            assertFalse(foreground.isCompleted)
            advanceTimeBy(5_000)
            val first = async { service.indexAllWorkspaceSources(listOf(unrelated.first().toUri())) }
            runCurrent()
            first.await()
            advanceTimeBy(5_000)
            runCurrent()
            assertFalse(foreground.isCompleted, "resident progress should extend the cold index wait")
            assertTrue(requests.isEmpty(), "more than 64 inputs are still cold")
            advanceTimeBy(2_000)
            val rest = async { service.indexAllWorkspaceSources((unrelated.drop(1) + helper).map { it.toUri() }) }
            runCurrent()
            rest.await()
            index.finish()
            runCurrent()
            val ready = assertIs<SnapshotAcquisition.Ready>(foreground.await())
            assertEquals(listOf(helper), requests.single().workspaceSources)
            val bound = assertNotNull(ready.snapshot.parseResult.ast).classes.single().getField("field").type.redirect()
            assertEquals("Helper", bound.nameWithoutPackage)
            assertNotNull(bound.getField("value"))
        } finally {
            service.shutdown()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an edit during the cold index wait retires the captured snapshot`(): Unit = runTest {
        val text = "class Target {}"
        val target = Files.writeString(root.resolve("Target.groovy"), text)
        repeat(65) { Files.writeString(root.resolve("C$it.groovy"), "class C$it {}") }
        val documents = DocumentProvider()
        val calls = AtomicInteger()
        val service = GroovyCompilationService(
            ioDispatcher = StandardTestDispatcher(testScheduler),
            documentProvider = documents,
            workerSessionDecorator = { delegate ->
                object : WorkerSession {
                    override fun parse(request: ParseRequest): ParseResult {
                        calls.incrementAndGet()
                        return delegate.parse(request)
                    }
                }
            },
        )
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            service.onDocumentOpened(target.toUri())
            documents.put(target.toUri(), text, DocumentVersion.of(1))
            val index = service.armColdIndex()
            val old = async { service.acquireSnapshot(target.toUri()) }
            runCurrent()
            assertFalse(old.isCompleted)
            documents.update(target.toUri(), "class Changed {}", DocumentVersion.of(2))
            index.finish()
            runCurrent()

            assertIs<SnapshotAcquisition.Stale>(old.await())
            assertEquals(0, calls.get(), "retired input must not reach the parser")
        } finally {
            service.shutdown()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `legacy compile refreshes companion edit during cold index wait`(): Unit = runTest {
        val text = "class Target { Companion value }"
        val target = Files.writeString(root.resolve("Target.groovy"), text)
        val companion = Files.writeString(root.resolve("Companion.groovy"), "class Companion {}")
        repeat(65) { Files.writeString(root.resolve("C$it.groovy"), "class C$it {}") }
        val documents = DocumentProvider()
        val requests = mutableListOf<ParseRequest>()
        val service = GroovyCompilationService(
            ioDispatcher = StandardTestDispatcher(testScheduler),
            documentProvider = documents,
            workerSessionDecorator = { delegate ->
                object : WorkerSession {
                    override fun parse(request: ParseRequest): ParseResult {
                        if (request.uri == target.toUri() && request.compilePhase > Phases.CONVERSION) {
                            requests.add(request)
                        }
                        return delegate.parse(request)
                    }
                }
            },
        )
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            service.onDocumentOpened(target.toUri())
            documents.put(target.toUri(), text, DocumentVersion.of(1))
            service.onDocumentOpened(companion.toUri())
            documents.put(companion.toUri(), "class Companion {}", DocumentVersion.of(1))
            val index = service.armColdIndex()
            val result = async { service.compile(target.toUri(), text) }
            runCurrent()
            assertFalse(result.isCompleted)
            val changed = "class Companion { String changed }"
            documents.update(companion.toUri(), changed, DocumentVersion.of(2))
            index.finish()
            runCurrent()

            assertNotNull(result.await().ast)
            assertEquals(changed, requests.single().openSources[companion.toUri()])
        } finally {
            service.shutdown()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `transient compile waits for cold disk facts before selecting sources`(): Unit = runTest {
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target {}")
        val helper = Files.writeString(root.resolve("Other.groovy"), "class Helper {}")
        val unrelated = (1..65).map { Files.writeString(root.resolve("C$it.groovy"), "class C$it {}") }
        val requests = mutableListOf<ParseRequest>()
        val service = GroovyCompilationService(
            ioDispatcher = StandardTestDispatcher(testScheduler),
            workerSessionDecorator = { delegate ->
                object : WorkerSession {
                    override fun parse(request: ParseRequest): ParseResult {
                        if (request.uri == target.toUri() && request.compilePhase > Phases.CONVERSION) {
                            requests.add(request)
                        }
                        return delegate.parse(request)
                    }
                }
            },
        )
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            val index = service.armColdIndex()
            val result = async { service.compileTransient(target.toUri(), "class Target { Helper value }") }
            runCurrent()
            assertFalse(result.isCompleted)
            assertTrue(requests.isEmpty())
            val indexing = async { service.indexAllWorkspaceSources((unrelated + helper).map { it.toUri() }) }
            runCurrent()
            indexing.await()
            index.finish()
            runCurrent()

            assertNotNull(result.await().ast)
            assertEquals(listOf(helper), requests.single().workspaceSources)
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `stat cache avoids re-reading unchanged closed files and invalidates on modification`() {
        val target = root.resolve("Target.groovy")
        val helper = Files.writeString(root.resolve("Helper.groovy"), "class Helper {}")
        val extra = Files.writeString(root.resolve("Extra.groovy"), "class Extra {}")
        val reads = Collections.synchronizedList(mutableListOf<Path>())
        val facts = InteractiveSourceFacts.withReaderForTest { path, limit, check ->
            reads.add(path)
            readWithin(path, limit, check)
        }
        val selected = mutableListOf<List<Path>>()
        val parser = GroovyParserFacade()
        val manager = WorkerSessionManager(object : WorkerSession {
            override fun parse(request: ParseRequest): ParseResult {
                if (request.parseMode == ParseMode.WORKSPACE && request.compilePhase > Phases.CONVERSION) {
                    selected.add(request.workspaceSources)
                }
                return parser.parse(request)
            }
        }) { error("unused") }
        val worker = facts.captureWorker(manager)

        fun runParse(content: String) {
            val request = ParseRequest(
                uri = target.toUri(),
                content = content,
                compilePhase = Phases.CANONICALIZATION,
                parseMode = ParseMode.WORKSPACE,
                workspaceSources = listOf(target, helper, extra),
            )
            facts.parse(request, worker).compilationUnit.classLoader.close()
        }

        runParse("class Target { Helper value }")
        assertEquals(setOf(helper, extra), reads.toSet())
        assertEquals(listOf(helper), selected.last())

        reads.clear()
        runParse("class Target { Helper edited }")
        assertTrue(reads.isEmpty(), "Unchanged closed files must not be re-read: $reads")
        assertEquals(listOf(helper), selected.last())

        // Referencing a previously unreached closed file reads it once to cache interactive names.
        reads.clear()
        runParse("class Target { Helper value; Extra extra }")
        assertEquals(listOf(extra), reads)
        assertEquals(listOf(helper, extra), selected.last())

        reads.clear()
        runParse("class Target { Helper one; Extra two }")
        assertTrue(reads.isEmpty(), "Cached interactive names must avoid re-reading closed files: $reads")
        assertEquals(listOf(helper, extra), selected.last())

        Files.writeString(helper, "class Helper { Extra nested }")
        reads.clear()
        runParse("class Target { Helper value }")
        assertEquals(listOf(helper), reads)
        assertEquals(listOf(helper, extra), selected.last())
    }

    @Test
    fun `workspace exceeding source char budget routes to on-demand locator instead of compiling all sources`(): Unit =
        runBlocking {
            val source = "class Target { Helper field }"
            val target = Files.writeString(root.resolve("Target.groovy"), source).toUri()
            val helper = Files.writeString(root.resolve("Other.groovy"), "class Helper { int diskField }").toUri()
            val pad = "x".repeat(700_000)
            repeat(3) { index ->
                Files.writeString(root.resolve("Big$index.groovy"), "// $pad\nclass Big$index {}")
            }
            val documents = DocumentProvider()
            val requests = Collections.synchronizedList(mutableListOf<ParseRequest>())
            val service = GroovyCompilationService(documentProvider = documents, workerSessionDecorator = { delegate ->
                object : WorkerSession {
                    override fun parse(request: ParseRequest): ParseResult {
                        if (request.uri == target && request.compilePhase > Phases.CONVERSION) {
                            requests.add(request)
                        }
                        return delegate.parse(request)
                    }
                }
            })
            try {
                service.updateWorkspaceModel(root, emptyList(), listOf(root))
                service.onDocumentOpened(target)
                documents.put(target, source, DocumentVersion.of(1))

                service.compile(target, source)
                val first = requests.single()
                assertEquals(ParseMode.WORKSPACE, first.parseMode)
                assertTrue(first.workspaceSources.isEmpty(), "Over-budget workspace must use on-demand locator")
                assertNotNull(first.workspaceClassLocator)

                assertNotNull(service.symbolIndexingService.indexFile(helper))
                assertNull(service.getParseResult(target), "Indexing a missed class must invalidate the cached parse")

                service.compile(target, source)
                val parsed = assertNotNull(service.getParseResult(target))
                assertTrue(parsed.outcome.stubbedClasses.isEmpty(), "${parsed.outcome}")
                val type = assertNotNull(parsed.ast).classes.single().getField("field").type.redirect()
                assertEquals("Other.groovy", Path.of(type.module.context.name).fileName.toString())
                assertNotNull(type.getField("diskField"))
                assertTrue(requests.all { it.workspaceSources.isEmpty() && it.workspaceClassLocator != null })
            } finally {
                service.shutdown()
            }
        }
}
