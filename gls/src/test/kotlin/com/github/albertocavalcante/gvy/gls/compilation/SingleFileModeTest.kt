// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.tools.ToolProvider
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SingleFileModeTest {
    @TempDir
    lateinit var root: Path

    private val documents = DocumentProvider()
    private val requests = CopyOnWriteArrayList<ParseRequest>()
    private val singleFile = ServerConfiguration(compilationMode = ServerConfiguration.CompilationMode.SINGLE_FILE)
    private val service = GroovyCompilationService(
        documentProvider = documents,
        workerSessionDecorator = { worker ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    requests.add(request)
                    return worker.parse(request)
                }
            }
        },
    )

    @AfterEach
    fun close(): Unit = service.shutdown()

    @ParameterizedTest
    @ValueSource(ints = [50, 200, 500])
    fun `interactive compiles do not submit unrelated sources`(count: Int): Unit = runBlocking {
        val source = "class Sample {}"
        val target = Files.writeString(root.resolve("Sample.groovy"), source).toUri()
        repeat(count) { Files.writeString(root.resolve("Other$it.groovy"), "class Other$it {}") }
        service.updateWorkspaceModel(root, emptyList(), listOf(root))
        assertEquals(count + 1, service.workspaceManager.current().sources.size)
        service.updateServerConfiguration(singleFile)
        service.onDocumentOpened(target)
        documents.put(target, source)

        service.compile(target, source)
        documents.put(target, "class Edited {}")
        assertIs<SnapshotAcquisition.Ready>(service.acquireSnapshot(target))
        service.compileTransient(target, "class Repair {}")
        service.ensureCompiled(root.resolve("Other0.groovy").toUri())

        assertEquals(
            listOf(source, "class Edited {}", "class Repair {}", "class Other0 {}"),
            requests.map {
                it.content
            },
        )
        requests.forEach {
            assertEquals(ParseMode.MINIMAL, it.parseMode)
            assertTrue(it.workspaceSources.isEmpty())
            assertNotNull(it.workspaceClassLocator)
        }
    }

    @Test
    fun `mode changes retire cached parses and preserve indexed unsaved companions`(): Unit = runBlocking {
        val target = root.resolve("Target.groovy").toUri()
        val source = "class Target { Helper field }"
        val helper = Files.writeString(root.resolve("Other.groovy"), "class Old {}").toUri()
        service.updateWorkspaceModel(root, emptyList(), listOf(root))
        service.onDocumentOpened(helper)
        documents.put(helper, "class Helper {}")
        service.compile(helper, "class Helper {}")
        service.onDocumentOpened(target)
        documents.put(target, source)
        service.compile(target, source)
        assertEquals(ParseMode.WORKSPACE, requests.last().parseMode)

        service.updateServerConfiguration(singleFile)
        service.compile(target, source)
        assertEquals(ParseMode.MINIMAL, requests.last().parseMode)
        val parsed = assertNotNull(service.getParseResult(target))
        assertTrue(parsed.outcome.stubbedClasses.isEmpty())
        val type = assertNotNull(parsed.ast).classes.single().getField("field").type.redirect()
        assertEquals("Helper", type.name)
        assertEquals("Other.groovy", Path.of(type.module.context.name).fileName.toString())

        service.updateServerConfiguration(ServerConfiguration())
        service.compile(target, source)
        assertEquals(ParseMode.WORKSPACE, requests.last().parseMode)
    }

    @Test
    fun `large workspace retires implicit source root class dependencies`(): Unit = runBlocking {
        val source = "class Target { pkg.Helper field }"
        val target = Files.writeString(root.resolve("Target.groovy"), source).toUri()
        repeat(MAX_INTERACTIVE_SOURCES) { Files.writeString(root.resolve("Extra$it.groovy"), "class Extra$it {}") }
        val java = Files.createDirectory(root.resolve("pkg")).resolve("Helper.java")
        fun writeHelper(field: String) {
            Files.writeString(java, "package pkg; public class Helper { public int $field; }")
            val javac = checkNotNull(ToolProvider.getSystemJavaCompiler())
            assertEquals(0, javac.run(null, null, null, "-proc:none", java.toString()))
        }

        writeHelper("before")
        service.updateWorkspaceModel(root, emptyList(), listOf(root))
        documents.put(target, source)
        service.compile(target, source)
        val parsed = assertNotNull(service.getParseResult(target))
        val type = assertNotNull(parsed.ast).classes.single().getField("field").type.redirect()
        assertNotNull(type.getField("before"))
        writeHelper("after")
        service.onClosedSourceChanged(root.resolve("pkg/Helper.class").toUri())
        assertNull(service.getParseResult(target), "a source-root class replacement must retire the old answer")
    }

    @Test
    fun `large workspace keeps an independent open parse after an unrelated disk change`(): Unit = runBlocking {
        val source = "class Open {}"
        val target = Files.writeString(root.resolve("File.groovy"), source).toUri()
        repeat(MAX_INTERACTIVE_SOURCES) { Files.writeString(root.resolve("Extra$it.groovy"), "class Extra$it {}") }
        service.updateWorkspaceModel(root, emptyList(), listOf(root))
        documents.put(target, source)

        service.compile(target, source)
        val parsed = assertNotNull(service.getParseResult(target))
        service.onClosedSourceChanged(root.resolve("Extra1.groovy").toUri())
        assertSame(parsed, service.getParseResult(target))
    }

    @Test
    fun `large workspace preserves a hierarchy beyond the locator limit`(): Unit = runBlocking {
        val source = "class Target extends Link0 {}"
        val target = Files.writeString(root.resolve("Target.groovy"), source).toUri()
        val hierarchy = (0..32).map { i ->
            val body = if (i == 32) "{ int deepest }" else "extends Link${i + 1} {}"
            Files.writeString(root.resolve("Other$i.groovy"), "class Link$i $body").toUri()
        }
        repeat(MAX_INTERACTIVE_SOURCES) { Files.writeString(root.resolve("Extra$it.groovy"), "class Extra$it {}") }
        service.updateWorkspaceModel(root, emptyList(), listOf(root))
        service.onDocumentOpened(target)
        documents.put(target, source)
        hierarchy.forEach { assertNotNull(service.symbolIndexingService.indexFile(it)) }

        service.compile(target, source)
        val result = assertNotNull(service.getParseResult(target))
        assertTrue(result.outcome.unlocatedClasses.isEmpty(), result.outcome.unlocatedClasses.toString())
        assertNotNull(assertNotNull(result.ast).classes.single().getField("deepest"))
    }

    @Test
    fun `large workspace requests resolve indexed classes without submitting all disk files`(): Unit = runBlocking {
        val source = "class Target { Helper field }"
        val target = Files.writeString(root.resolve("Target.groovy"), source).toUri()
        val helper = Files.writeString(root.resolve("Other.groovy"), "class Helper { int diskField }").toUri()
        repeat(MAX_INTERACTIVE_SOURCES) { Files.writeString(root.resolve("Extra$it.groovy"), "class Extra$it {}") }
        service.updateWorkspaceModel(root, emptyList(), listOf(root))
        service.onDocumentOpened(target)
        documents.put(target, source)

        service.compile(target, source)
        val first = requests.first { it.uri == target }
        assertEquals(ParseMode.WORKSPACE, first.parseMode)
        assertEquals(0, first.workspaceSources.size, "large disk sets must not be sent to the editor compiler")
        assertNotNull(first.workspaceClassLocator)
        assertNotNull(service.symbolIndexingService.indexFile(helper))
        assertNull(service.getParseResult(target), "a new locator answer must invalidate the missing class")
        service.compile(target, source)
        val parsed = assertNotNull(service.getParseResult(target))
        val type = assertNotNull(parsed.ast).classes.single().getField("field").type.redirect()
        assertEquals("Other.groovy", Path.of(type.module.context.name).fileName.toString())
        assertNotNull(type.getField("diskField"))
        service.onClosedSourceChanged(helper)
        assertNull(service.getParseResult(target), "a watched dependency must still retire the published parse")
        service.compile(target, source)

        service.onDocumentOpened(helper)
        documents.put(helper, "class Helper { int liveField }")
        assertNull(service.getParseResult(target))
        val repair = service.compileTransient(target, "class Target { Helper repaired }")
        try {
            val live = assertNotNull(repair.ast).classes.single().getField("repaired").type.redirect()
            assertNotNull(live.getField("liveField"))
            assertNull(live.getField("diskField"))
        } finally {
            repair.compilationUnit.classLoader.close()
        }
        service.acquireSnapshot(target)
        assertTrue(requests.filter { it.uri == target }.all { it.workspaceSources.isEmpty() })
    }

    @Test
    fun `a previously missing class is resolved after indexing its differently named file`(): Unit = runBlocking {
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target { Helper field }").toUri()
        val helper = Files.writeString(root.resolve("Other.groovy"), "class Helper {}")
        service.updateWorkspaceModel(root, emptyList(), listOf(root))
        service.updateServerConfiguration(singleFile)
        service.onDocumentOpened(target)
        val source = "class Target { Helper field }"
        documents.put(target, source)

        service.compile(target, source)
        val missing = assertNotNull(service.getParseResult(target))
        assertTrue(missing.outcome.stubbedClasses.contains("Helper"), "${missing.outcome}")
        assertNotNull(service.symbolIndexingService.indexFile(helper.toUri()))
        service.compile(target, source)

        val resolved = assertNotNull(service.getParseResult(target))
        assertTrue(resolved.outcome.stubbedClasses.isEmpty(), "${resolved.outcome}")
        val type = assertNotNull(resolved.ast).classes.single().getField("field").type.redirect()
        assertEquals("Other.groovy", Path.of(type.module.context.name).fileName.toString())
        val count = requests.size
        service.compile(target, source)
        assertEquals(count, requests.size, "the target's own index write must not invalidate warm reuse")
    }

    @Test
    fun `a changed locator answer cannot publish an in flight compile`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val held = AtomicBoolean(false)
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target { Helper field }").toUri()
        val helper = Files.writeString(root.resolve("Other.groovy"), "class Helper {}")
        val local = GroovyCompilationService(documentProvider = documents, workerSessionDecorator = { worker ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    val locator = request.workspaceClassLocator
                    if (request.uri != target || locator == null) return worker.parse(request)
                    return worker.parse(
                        request.copy(workspaceClassLocator = { name ->
                            val answer = locator(name)
                            if (name == "Helper" && held.compareAndSet(false, true)) {
                                entered.countDown()
                                check(release.await(10, TimeUnit.SECONDS))
                            }
                            answer
                        }),
                    )
                }
            }
        })
        try {
            local.updateWorkspaceModel(root, emptyList(), listOf(root))
            local.updateServerConfiguration(singleFile)
            local.onDocumentOpened(target)
            val source = "class Target { Helper field }"
            documents.put(target, source)
            val compiling = async(Dispatchers.Default) { runCatching { local.compile(target, source) } }
            assertTrue(entered.await(10, TimeUnit.SECONDS), "locator was not called")
            assertNotNull(local.symbolIndexingService.indexFile(helper.toUri()))
            release.countDown()
            assertIs<ResponseErrorException>(withTimeout(10_000) { compiling.await() }.exceptionOrNull())
            assertNull(local.getParseResult(target), "the compile used a retired locator answer")

            local.compile(target, source)
            val resolved = assertNotNull(local.getParseResult(target))
            assertTrue(resolved.outcome.stubbedClasses.isEmpty(), "${resolved.outcome}")
        } finally {
            release.countDown()
            local.shutdown()
        }
    }

    @Test
    fun `a transient compile rejects a locator answer changed during parsing`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val held = AtomicBoolean(false)
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target { Helper field }").toUri()
        val helper = Files.writeString(root.resolve("Other.groovy"), "class Helper {}")
        val local = GroovyCompilationService(documentProvider = documents, workerSessionDecorator = { worker ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    val locator = request.workspaceClassLocator
                    if (request.uri != target || locator == null) return worker.parse(request)
                    return worker.parse(
                        request.copy(workspaceClassLocator = { name ->
                            val answer = locator(name)
                            if (name == "Helper" && held.compareAndSet(false, true)) {
                                entered.countDown()
                                check(release.await(10, TimeUnit.SECONDS))
                            }
                            answer
                        }),
                    )
                }
            }
        })
        try {
            local.updateWorkspaceModel(root, emptyList(), listOf(root))
            local.updateServerConfiguration(singleFile)
            local.onDocumentOpened(target)
            documents.put(target, "class Target { Helper field }")
            val compiling = async(Dispatchers.Default) {
                runCatching { local.compileTransient(target, "class Target { Helper field }") }
            }
            assertTrue(entered.await(10, TimeUnit.SECONDS), "locator was not called")
            assertNotNull(local.symbolIndexingService.indexFile(helper.toUri()))
            release.countDown()
            assertIs<ResponseErrorException>(withTimeout(10_000) { compiling.await() }.exceptionOrNull())
        } finally {
            release.countDown()
            local.shutdown()
        }
    }

    @Test
    fun `an unrelated index update does not invalidate a resolved single file result`(): Unit = runBlocking {
        val source = "class Target { Helper field }"
        val target = Files.writeString(root.resolve("Target.groovy"), source).toUri()
        val helper = Files.writeString(root.resolve("Other.groovy"), "class Helper {}")
        val unrelated = Files.writeString(root.resolve("Unrelated.groovy"), "class Unrelated {}")
        service.updateWorkspaceModel(root, emptyList(), listOf(root))
        service.updateServerConfiguration(singleFile)
        assertNotNull(service.symbolIndexingService.indexFile(helper.toUri()))
        service.onDocumentOpened(target)
        documents.put(target, source)
        service.compile(target, source)
        val before = assertNotNull(service.getParseResult(target))
        assertTrue(before.outcome.stubbedClasses.isEmpty())

        assertNotNull(service.symbolIndexingService.indexFile(unrelated.toUri()))
        assertTrue(service.getParseResult(target) === before)
        val count = requests.size
        service.compile(target, source)
        assertEquals(count, requests.size, "an unrelated indexed class must not trigger a new compile")
    }

    @Test
    fun `a same named open buffer wins over its disk file`(): Unit = runBlocking {
        val source = "class Target { Helper field }"
        val target = Files.writeString(root.resolve("Target.groovy"), source).toUri()
        val helper = Files.writeString(root.resolve("Helper.groovy"), "class Helper { String diskField }").toUri()
        service.updateWorkspaceModel(root, emptyList(), listOf(root))
        service.updateServerConfiguration(singleFile)
        service.onDocumentOpened(helper)
        documents.put(helper, "class Helper { String unsavedField }")
        service.compile(helper, "class Helper { String unsavedField }")
        service.onDocumentOpened(target)
        documents.put(target, source)

        service.compile(target, source)

        val parsed = assertNotNull(service.getParseResult(target))
        val helperType = assertNotNull(parsed.ast).classes.single().getField("field").type.redirect()
        assertNotNull(helperType.getField("unsavedField"), "the open buffer must replace its disk copy")
        assertNull(helperType.getField("diskField"))
    }

    @Test
    fun `an unsaved companion edit invalidates the target before debounce`(): Unit = runBlocking {
        val source = "class Target { Helper field }"
        val target = Files.writeString(root.resolve("Target.groovy"), source).toUri()
        val helper = Files.writeString(root.resolve("Other.groovy"), "class Helper {}").toUri()
        service.updateWorkspaceModel(root, emptyList(), listOf(root))
        service.updateServerConfiguration(singleFile)
        service.onDocumentOpened(helper)
        documents.put(helper, "class Helper { String oldField }")
        service.compile(helper, "class Helper { String oldField }")
        service.onDocumentOpened(target)
        documents.put(target, source)
        service.compile(target, source)
        assertNotNull(service.getParseResult(target))

        // didChange updates the buffer before the debounced compilation invalidates caches.
        documents.put(helper, "class Helper { String newField }")

        assertNull(service.getParseResult(target), "the cached target used the old open buffer")
        service.compile(target, source)
        val parsed = assertNotNull(service.getParseResult(target))
        val type = assertNotNull(parsed.ast).classes.single().getField("field").type.redirect()
        assertNotNull(type.getField("newField"))
        assertNull(type.getField("oldField"))
    }

    @Test
    fun `reindexing changed source at the same path invalidates the target`(): Unit = runBlocking {
        val source = "class Target { Helper field }"
        val target = Files.writeString(root.resolve("Target.groovy"), source).toUri()
        val helper = Files.writeString(root.resolve("Other.groovy"), "class Helper { String oldField }")
        service.updateWorkspaceModel(root, emptyList(), listOf(root))
        service.updateServerConfiguration(singleFile)
        assertNotNull(service.symbolIndexingService.indexFile(helper.toUri()))
        service.onDocumentOpened(target)
        documents.put(target, source)
        service.compile(target, source)
        assertNotNull(service.getParseResult(target))

        Files.writeString(helper, "class Helper { String newField }")
        assertNotNull(service.symbolIndexingService.indexFile(helper.toUri()))

        assertNull(service.getParseResult(target), "the cached target used the old disk content")
        service.compile(target, source)
        val parsed = assertNotNull(service.getParseResult(target))
        val type = assertNotNull(parsed.ast).classes.single().getField("field").type.redirect()
        assertNotNull(type.getField("newField"))
        assertNull(type.getField("oldField"))
    }

    @Test
    fun `a transient parse held across a mode change is rejected`(): Unit = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target {}").toUri()
        val local = GroovyCompilationService(documentProvider = documents, workerSessionDecorator = { worker ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    if (request.uri == target) {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    return worker.parse(request)
                }
            }
        })
        try {
            local.updateWorkspaceModel(root, emptyList(), listOf(root))
            local.updateServerConfiguration(singleFile)
            local.onDocumentOpened(target)
            documents.put(target, "class Target {}")
            val compiling = async(Dispatchers.Default) {
                runCatching { local.compileTransient(target, "class Target {}") }
            }
            assertTrue(entered.await(10, TimeUnit.SECONDS), "parse did not start")
            local.updateServerConfiguration(ServerConfiguration())
            release.countDown()
            assertIs<ResponseErrorException>(withTimeout(10_000) { compiling.await() }.exceptionOrNull())
        } finally {
            release.countDown()
            local.shutdown()
        }
    }
}
