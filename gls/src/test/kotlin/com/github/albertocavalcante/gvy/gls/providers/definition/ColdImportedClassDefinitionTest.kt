// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ColdImportedClassDefinitionTest {
    @TempDir
    lateinit var root: Path
    private val documents = DocumentProvider()
    private val service = GroovyCompilationService(documentProvider = documents)

    @AfterEach
    fun close() {
        service.shutdown()
    }

    @Test
    fun `cold single-file definition uses the bound imported class before disk indexing`(): Unit = runBlocking {
        val target = Files.writeString(root.resolve("Use.groovy"), "import example.Helper\nHelper.work()\n")
        val packageDir = Files.createDirectories(root.resolve("src/example"))
        val declared = Files.writeString(
            packageDir.resolve("Helper.groovy"),
            "package example\n\nclass Helper { static void work() {} }\n",
        )
        service.updateWorkspaceModel(root, emptyList(), listOf(root.resolve("src")))
        service.updateServerConfiguration(
            ServerConfiguration(compilationMode = ServerConfiguration.CompilationMode.SINGLE_FILE),
        )
        service.onDocumentOpened(target.toUri())
        val text = Files.readString(target)
        documents.put(target.toUri(), text)
        val index = service.armColdIndex()
        try {
            val compilation = service.compile(target.toUri(), text)
            assertTrue(compilation.isSuccess, "the source root must bind the imported class")
            val parsed = assertNotNull(service.getParseResult(target.toUri()))
            val imported = assertNotNull(parsed.ast).imports.single().type.redirect()
            assertEquals("example.Helper", imported.name)
            assertNotNull(imported.getDeclaredMethods("work").singleOrNull())
            assertEquals(declared, Path.of(URI.create(imported.module.context.name)))
            assertNull(service.symbolIndexingService.getSymbolIndex(declared.toUri()))

            val locations = withTimeout(10_000) {
                DefinitionProvider(service).lookupDefinitions(target.toUri().toString(), Position(1, 1)).getOrThrow()
            }
            assertEquals(listOf(declared.toUri().toString()), locations.map { it.uri })
            assertEquals(2, locations.single().range.start.line)
            val link = DefinitionProvider(service).lookupDefinitionLinks(target.toUri().toString(), Position(1, 1))
                .getOrThrow().single()
            assertEquals(locations.single().uri, link.targetUri)
            assertEquals(locations.single().range, link.targetRange)
        } finally {
            index.finish()
        }
    }

    @Test
    fun `alias uses its actual imported binding while indexing is pending`(): Unit = runBlocking {
        val (source, declared) = prepare("import example.Helper as Util\nUtil.work()\n")
        val index = service.armColdIndex()
        try {
            val result = DefinitionProvider(service).lookupDefinitions(source.toUri().toString(), Position(1, 1))
            assertEquals(listOf(declared.toUri().toString()), result.getOrThrow().map { it.uri })
        } finally {
            index.finish()
        }
    }

    @Test
    fun `a partially indexed namesake cannot replace a compiler-bound source`(): Unit = runBlocking {
        val other = Files.createDirectories(root.resolve("src/other"))
        val namesake = Files.writeString(other.resolve("Helper.groovy"), "package other\nclass Helper {}\n")
        val (source, declared) = prepare("import example.Helper\nHelper.work()\n")
        assertNotNull(service.symbolIndexingService.indexFile(namesake.toUri()))
        assertNull(service.symbolIndexingService.getSymbolIndex(declared.toUri()))
        val result = DefinitionProvider(service).lookupDefinitions(source.toUri().toString(), Position(1, 1))
        assertEquals(listOf(declared.toUri().toString()), result.getOrThrow().map { it.uri })
    }

    @Test
    fun `changed declaration is not returned from an old binding`(): Unit = runBlocking {
        val (source, declared) = prepare("import example.Helper\nHelper.work()\n")
        Files.writeString(declared, "package example\nclass Other {}\n")
        val result = DefinitionProvider(service).lookupDefinitions(source.toUri().toString(), Position(1, 1))
        assertTrue(result.getOrThrow().isEmpty())
    }

    @Test
    fun `a stale workspace binding cannot fall through to a classpath namesake`(): Unit = runBlocking {
        val classes = Files.createDirectory(root.resolve("classes"))
        val (source, declared) = prepare("import example.Helper\nHelper.work()\n", classpath = listOf(classes))
        val binary = Files.createDirectories(classes.resolve("example")).resolve("Helper.class")
        Files.write(binary, byteArrayOf())
        assertEquals(binary.toUri(), service.findClasspathClass("example.Helper"))
        Files.writeString(declared, "package example\nclass Other {}\n")
        val result = DefinitionProvider(service).lookupDefinitions(source.toUri().toString(), Position(1, 1))
        assertEquals(emptyList(), result.getOrThrow())
    }

    @Test
    fun `duplicate bound class across source roots is not guessed`(): Unit = runBlocking {
        val second = Files.createDirectories(root.resolve("other/example"))
        Files.writeString(second.resolve("Helper.groovy"), "package example\nclass Helper {}\n")
        val (source, _) = prepare("import example.Helper\nHelper.work()\n", listOf(root.resolve("other")))
        val result = DefinitionProvider(service).lookupDefinitions(source.toUri().toString(), Position(1, 1))
        assertTrue(result.getOrThrow().isEmpty())
    }

    @Test
    fun `cancelled bound source lookup propagates cancellation`(): Unit = runBlocking {
        val (source, _) = prepare("import example.Helper\nHelper.work()\n")
        val snapshot = assertNotNull(service.getCompiledSnapshot(source.toUri()))
        val binding = BoundClassDefinition(
            service,
        ).capture(source.toUri(), "example.Helper", snapshot.parseResult.astModel)
        assertNotNull(binding)
        val entered = CompletableDeferred<Unit>()
        val read = CompletableDeferred<String?>()
        val lookup = async(start = CoroutineStart.UNDISPATCHED) {
            BoundClassDefinition(service) {
                entered.complete(Unit)
                read.await()
            }.resolve(binding)
        }
        withTimeout(10_000) { entered.await() }
        lookup.cancelAndJoin()
        assertFailsWith<kotlinx.coroutines.CancellationException> { lookup.await() }
    }

    @Test
    fun `an edited requesting document retires a suspended bound lookup`(): Unit = runBlocking {
        val (source, declared) = prepare("import example.Helper\nHelper.work()\n")
        val snapshot = assertNotNull(service.getCompiledSnapshot(source.toUri()))
        val binding = BoundClassDefinition(
            service,
        ).capture(source.toUri(), "example.Helper", snapshot.parseResult.astModel)
        assertNotNull(binding)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val lookup = async(start = CoroutineStart.UNDISPATCHED) {
            BoundClassDefinition(service) { path ->
                entered.complete(Unit)
                release.await()
                Files.readString(path)
            }.resolve(binding)
        }
        withTimeout(10_000) { entered.await() }
        documents.put(source.toUri(), "println 'changed'\n")
        release.complete(Unit)
        assertNull(withTimeout(10_000) { lookup.await() })
        assertTrue(Files.exists(declared))
    }

    private suspend fun prepare(
        script: String,
        extraRoots: List<Path> = emptyList(),
        classpath: List<Path> = emptyList(),
    ): Pair<Path, Path> {
        val source = Files.writeString(root.resolve("Use.groovy"), script)
        val directory = Files.createDirectories(root.resolve("src/example"))
        val declared = Files.writeString(
            directory.resolve("Helper.groovy"),
            "package example\n\nclass Helper { static void work() {} }\n",
        )
        service.updateWorkspaceModel(root, classpath, listOf(root.resolve("src")) + extraRoots)
        service.updateServerConfiguration(
            ServerConfiguration(compilationMode = ServerConfiguration.CompilationMode.SINGLE_FILE),
        )
        service.onDocumentOpened(source.toUri())
        documents.put(source.toUri(), script)
        assertTrue(service.compile(source.toUri(), script).isSuccess)
        return source to declared
    }
}
