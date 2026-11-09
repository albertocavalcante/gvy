package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.providers.testing.TestDiscoveryProvider
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.services.GroovyWorkspaceService
import com.github.albertocavalcante.gvy.testing.registry.TestFrameworkRegistry
import com.github.albertocavalcante.gvy.testing.spock.SpockTestDetector
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.codehaus.groovy.control.Phases
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A processed disk notification must not leave discovery with another source's cached parse. */
class DiscoveryArtifactFreshnessTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `a processed closed file change cannot retain the old script parse`(): Unit = runTest {
        Fixture(directory, StandardTestDispatcher(testScheduler)).use { fixture ->
            fixture.cacheScript()

            fixture.changeDisk(DISK_SPEC)

            val semantic = assertNotNull(fixture.service.getWorkspaceSymbolIndex()?.getDocumentSnapshot(fixture.uri))
            assertEquals(DISK_SPEC, semantic.sourceText, "The actual disk refresh must have completed")
            val cached = fixture.service.compilationCacheService.getCachedWithContent(fixture.uri)
            assertTrue(
                cached == null || cached.first == DISK_SPEC,
                "A disk refresh may evict the parse, but must not leave another source cached beside current facts",
            )
            if (cached != null) {
                val spec = assertNotNull(cached.second.ast).classes.single()
                assertEquals("ChangedSpec", spec.name)
                assertEquals("spock.lang.Specification", spec.superClass.name)
                assertContains(spec.methods.map { it.name }, "disk feature")
                assertFalse(spec.isScript, "Changing the source label alone must not validate an old Script AST")
            }
        }
    }

    @Test
    fun `test discovery still finds a closed script that becomes a Spock specification`(): Unit = runTest {
        Fixture(directory, StandardTestDispatcher(testScheduler)).use { fixture ->
            fixture.cacheScript()

            fixture.changeDisk(DISK_SPEC)
            val suites = fixture.discovery.discoverTests(directory.toUri().toString())

            assertEquals(listOf("ChangedSpec"), suites.map { it.suite })
            assertEquals(listOf("disk feature"), suites.single().tests.map { it.test })
            assertEquals(DISK_SPEC, fixture.service.getCompiledContent(fixture.uri))
        }
    }

    @Test
    fun `a watched disk change preserves the open unsaved specification and its discovery`(): Unit = runTest {
        Fixture(directory, StandardTestDispatcher(testScheduler)).use { fixture ->
            fixture.documents.put(fixture.uri, BUFFER_SPEC, 7)
            fixture.service.compile(fixture.uri, BUFFER_SPEC, compilePhase = Phases.CONVERSION)
            val snapshot = assertNotNull(fixture.documents.getSnapshot(fixture.uri))
            val parsed = assertNotNull(fixture.service.getParseResult(fixture.uri))
            val symbols = assertNotNull(fixture.service.getSymbolStorage(fixture.uri))
            val semantic = assertNotNull(fixture.service.getWorkspaceSymbolIndex()?.getDocumentSnapshot(fixture.uri))

            fixture.changeDisk(DISK_SPEC)
            val suites = fixture.discovery.discoverTests(directory.toUri().toString())

            assertSame(snapshot, fixture.documents.getSnapshot(fixture.uri))
            assertSame(parsed, fixture.service.getParseResult(fixture.uri))
            assertSame(symbols, fixture.service.getSymbolStorage(fixture.uri))
            assertSame(semantic.document, fixture.service.getWorkspaceSymbolIndex()?.getDocument(fixture.uri))
            assertEquals(BUFFER_SPEC, fixture.service.getCompiledContent(fixture.uri))
            assertEquals(BUFFER_SPEC, semantic.sourceText)
            assertEquals(listOf("BufferSpec"), suites.map { it.suite })
            assertEquals(listOf("buffer feature"), suites.single().tests.map { it.test })
        }
    }

    private class Fixture(root: Path, dispatcher: CoroutineDispatcher) : AutoCloseable {
        private val path = Files.createDirectories(root.resolve("src")).resolve("ChangedSpec.groovy")
        val uri = path.toUri()
        val documents = DocumentProvider()
        private val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val service = GroovyCompilationService(
            parentClassLoader = DiscoveryArtifactFreshnessTest::class.java.classLoader,
            ioDispatcher = dispatcher,
            documentProvider = documents,
        )
        private val workspace = GroovyWorkspaceService(service, service.symbolIndexingService, scope)
        val discovery = TestDiscoveryProvider(
            service,
            TestFrameworkRegistry().apply { registerIfAbsent(SpockTestDetector()) },
        )

        init {
            Files.writeString(path, SCRIPT)
            service.workspaceManager.initializeWorkspace(root)
            assertContains(service.workspaceManager.getWorkspaceSourceUris(), uri)
        }

        suspend fun cacheScript() {
            service.compile(uri, SCRIPT)
            val parsed = assertNotNull(service.getParseResult(uri))
            val script = assertNotNull(parsed.ast).classes.single()
            assertEquals("ChangedSpec", script.name)
            assertEquals("groovy.lang.Script", script.superClass.name)
        }

        suspend fun changeDisk(source: String) {
            Files.writeString(path, source)
            workspace.didChangeWatchedFiles(
                DidChangeWatchedFilesParams(listOf(FileEvent(uri.toString(), FileChangeType.Changed))),
            )
            val jobs = scope.coroutineContext.job.children.toList()
            assertTrue(jobs.isNotEmpty(), "The real Changed handler must schedule its refresh")
            jobs.joinAll()
            assertTrue(jobs.all { it.isCompleted })
            assertFalse(jobs.any { it.isCancelled })
        }

        override fun close() {
            scope.cancel()
            service.clearCaches()
        }
    }

    private companion object {
        const val SCRIPT = "println 'before'\n"
        val DISK_SPEC = """
            class ChangedSpec extends spock.lang.Specification {
                def "disk feature"() {
                    expect: true
                }
            }
        """.trimIndent()
        val BUFFER_SPEC = """
            class BufferSpec extends spock.lang.Specification {
                def "buffer feature"() {
                    expect: true
                }
            }
        """.trimIndent()
    }
}
