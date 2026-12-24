package com.github.albertocavalcante.gvy.gls.sources

import com.github.javaparser.JavaParser
import com.github.albertocavalcante.gvy.build.ResolvedArtifactCoordinates
import com.github.albertocavalcante.gvy.build.SourceArtifactResolver
import com.github.albertocavalcante.gvy.build.VerifiedSourceArtifactResolver
import com.github.albertocavalcante.gvy.build.VerifiedSourceArtifactRequest
import com.github.albertocavalcante.gvy.build.VerifiedSourceArtifactResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Public source behavior: no inferred coordinates, stale results, wrong versions or fabricated declaration ranges. */
class SourceNavigationServiceTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `adjacent sources win without a resolver call and exact annotation name is selected`() = runBlocking {
        val resolver = RecordingResolver()
        val symbol = binary("selected/library.jar")
        sourceJar(directory.resolve("selected/library-sources.jar"), JAVA_SOURCE)
        service(resolver).use { navigation ->
            val located = assertIs<SourceLookupResult.Located>(navigation.locate(symbol, context()))
            val lines = Files.readString(Path.of(located.uri)).lines()
            val name = located.definition.nameRange
            assertEquals("Anno", lines[name.startLine].substring(name.startCharacter, name.endCharacter))
            assertEquals(0, resolver.calls.get())
            assertTrue(located.definition.declarationRange.contains(name))
        }
    }

    @Test
    fun `unknown coordinates do not become a filename or Gradle-cache guess`() = runBlocking {
        val resolver = RecordingResolver()
        val symbol = binary(".gradle/caches/modules-2/files-2.1/com.acme/library/1.0/abcdef/library-1.0.jar", coordinates = null)
        service(resolver).use { navigation ->
            assertEquals(SourceLookupResult.Unavailable(MissingSourceReason.UNKNOWN_ORIGIN), navigation.locate(symbol, context()))
            assertEquals(0, resolver.calls.get())
        }
    }

    @Test
    fun `verified download uses exact producer coordinates and warm navigation performs no additional work`() = runBlocking {
        val source = sourceJar(directory.resolve("download.jar"), JAVA_SOURCE)
        val resolver = RecordingResolver { VerifiedSourceArtifactResult.Available(source, digest(source)) }
        val symbol = binary("selected/library.jar")
        service(resolver).use { navigation ->
            val first = assertIs<SourceLookupResult.Located>(navigation.locate(symbol, context(download = true)))
            repeat(3) { assertEquals(first, navigation.locate(symbol, context(download = true))) }
            assertEquals(COORDINATES, resolver.lastCoordinates)
            assertEquals(digest((symbol.origin as SourceOrigin.Archive).binaryJar), resolver.lastBinaryDigest)
            assertEquals(1, resolver.calls.get())
            assertEquals(mapOf("archiveImports" to 1L, "archiveIndexes" to 1L, "sourceMaterializations" to 1L, "declarationInspections" to 1L), navigation.getStatistics())
        }
    }

    @Test
    fun `same filename and FQN in two origins never reuse the other version`() = runBlocking {
        val first = binary("one/library.jar")
        val second = binary("two/library.jar")
        sourceJar(directory.resolve("one/library-sources.jar"), JAVA_SOURCE + "\n// version one")
        sourceJar(directory.resolve("two/library-sources.jar"), JAVA_SOURCE + "\n// version two")
        service().use { navigation ->
            val one = assertIs<SourceLookupResult.Located>(navigation.locate(first, context("one")))
            val two = assertIs<SourceLookupResult.Located>(navigation.locate(second, context("two")))
            assertNotEquals(one.uri, two.uri)
            assertTrue(Files.readString(Path.of(one.uri)).contains("version one"))
            assertTrue(Files.readString(Path.of(two.uri)).contains("version two"))
        }
    }

    @Test
    fun `wrong package yields file-only result rather than a simple-name declaration guess`() = runBlocking {
        val symbol = binary("selected/library.jar")
        sourceJar(directory.resolve("selected/library-sources.jar"), "package other; public @interface Anno {}")
        service().use { navigation ->
            assertIs<SourceLookupResult.FileOnly>(navigation.locate(symbol, context()))
        }
    }

    @Test
    fun `local-only policy is passed through and explicit retry bypasses missing-source cache`() = runBlocking {
        val resolver = RecordingResolver { VerifiedSourceArtifactResult.NotAvailable }
        val symbol = binary("selected/library.jar")
        service(resolver).use { navigation ->
            repeat(2) { assertIs<SourceLookupResult.Unavailable>(navigation.locate(symbol, context())) }
            assertEquals(1, resolver.calls.get())
            assertEquals(false, resolver.lastAllowDownload)
            navigation.retrySource(symbol, context(download = true))
            assertEquals(2, resolver.calls.get())
            assertEquals(true, resolver.lastAllowDownload)
        }
    }

    @Test
    fun `retry does not join an older pending request`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val source = sourceJar(directory.resolve("download.jar"), JAVA_SOURCE)
        val resolver = RecordingResolver { call ->
            if (call == 1) { started.complete(Unit); release.await(); VerifiedSourceArtifactResult.NotAvailable }
            else VerifiedSourceArtifactResult.Available(source, digest(source))
        }
        val symbol = binary("selected/library.jar")
        service(resolver).use { navigation ->
            val older = async { navigation.locate(symbol, context(download = true)) }
            started.await()
            val retried = assertIs<SourceLookupResult.Located>(navigation.retrySource(symbol, context(download = true)))
            release.complete(Unit)
            older.await()
            assertEquals(retried, navigation.locate(symbol, context(download = true)))
            assertEquals(2, resolver.calls.get())
        }
    }

    @Test
    fun `transport failures are not cached as source absence`() = runBlocking {
        val resolver = RecordingResolver { VerifiedSourceArtifactResult.Failed }
        service(resolver).use { navigation ->
            val symbol = binary("selected/library.jar")
            repeat(2) { assertEquals(SourceLookupResult.Failed(SourceFailure.IO_FAILURE), navigation.locate(symbol, context(download = true))) }
            assertEquals(2, resolver.calls.get())
        }
    }

    @Test
    fun `context retired during lookup cannot publish a location`() = runBlocking {
        var current = true
        val resolver = RecordingResolver { current = false; VerifiedSourceArtifactResult.NotAvailable }
        service(resolver).use { navigation ->
            val held = SourceLookupContext(SourceContextIdentity("held"), SourceLookupPolicy.ALLOW_VERIFIED_DOWNLOADS) { current }
            assertEquals(SourceLookupResult.Stale, navigation.locate(binary("selected/library.jar"), held))
        }
    }

    @Test
    fun `concurrent requesters share verified acquisition indexing extraction and declaration parsing`() = runBlocking {
        val source = sourceJar(directory.resolve("download.jar"), JAVA_SOURCE)
        val resolver = RecordingResolver { VerifiedSourceArtifactResult.Available(source, digest(source)) }
        val symbol = binary("selected/library.jar")
        service(resolver).use { navigation ->
            val results = List(12) { async { navigation.locate(symbol, context(download = true)) } }.awaitAll()
            results.forEach { assertIs<SourceLookupResult.Located>(it) }
            assertEquals(1, resolver.calls.get())
            assertEquals(1L, navigation.getStatistics()["declarationInspections"])
            assertEquals(1L, navigation.getStatistics()["sourceMaterializations"])
            assertEquals(1L, navigation.getStatistics()["archiveImports"])
        }
    }

    @Test
    fun `local attachment survives service restart but rejects changed binary content`() = runBlocking {
        val symbol = binary("selected/library.jar", coordinates = null)
        val attached = sourceJar(directory.resolve("chosen-sources.zip"), JAVA_SOURCE)
        service().use { assertIs<SourceLookupResult.Located>(it.attachSource(symbol, context(), attached, null)) }
        service().use { assertIs<SourceLookupResult.Located>(it.locate(symbol, context())) }
        Files.writeString((symbol.origin as SourceOrigin.Archive).binaryJar, "changed binary")
        service().use { assertEquals(SourceLookupResult.Failed(SourceFailure.INTEGRITY_MISMATCH), it.locate(symbol, context())) }
    }

    @Test
    fun `attachment expected digest is enforced before malformed archive parsing`() = runBlocking {
        val symbol = binary("selected/library.jar")
        val malformed = directory.resolve("chosen.jar").also { Files.writeString(it, "not an archive") }
        service().use { navigation ->
            assertEquals(SourceLookupResult.Failed(SourceFailure.INTEGRITY_MISMATCH), navigation.attachSource(symbol, context(), malformed, "0".repeat(64)))
            assertIs<SourceLookupResult.Unavailable>(navigation.locate(symbol, context()))
        }
    }

    @Test
    fun `exact bundled Groovy annotations are available offline from generated verified resources`() = runBlocking {
        val catalog = BundledSourceCatalog()
        val component = assertNotNull(catalog.component(), "Both Gradle and Bazel must put the generated source manifest on the runtime classpath")
        val resolver = RecordingResolver { error("Bundled sources must never use Maven") }
        service(resolver).use { navigation ->
            for (name in listOf("CompileStatic", "Immutable")) {
                val symbol = ResolvedExternalSymbol("groovy.transform.$name", SourceOrigin.Bundled(component.id, URI.create("file:///server/gls.jar")))
                val located = assertIs<SourceLookupResult.Located>(navigation.locate(symbol, context()))
                val lines = Files.readString(Path.of(located.uri)).lines()
                val span = located.definition.nameRange
                assertEquals(name, lines[span.startLine].substring(span.startCharacter, span.endCharacter))
            }
            assertEquals(0, resolver.calls.get())
        }
    }

    @Test
    fun `downloaded verified sources are immediately reusable by ordinary local-only navigation`() = runBlocking {
        val source = sourceJar(directory.resolve("download.jar"), JAVA_SOURCE)
        val resolver = RecordingResolver { call ->
            if (call == 1) VerifiedSourceArtifactResult.NotAvailable
            else VerifiedSourceArtifactResult.Available(source, digest(source))
        }
        val symbol = binary("selected/library.jar")
        service(resolver).use { navigation ->
            assertIs<SourceLookupResult.Unavailable>(navigation.locate(symbol, context()))
            val downloaded = assertIs<SourceLookupResult.Located>(navigation.retrySource(symbol, context(download = true)))
            assertEquals(downloaded, navigation.locate(symbol, context()))
            assertEquals(2, resolver.calls.get())
        }
    }

    @Test
    fun `selected binary mismatch remains explicit source absence without parsing public source bytes`() = runBlocking {
        val resolver = RecordingResolver { VerifiedSourceArtifactResult.BinaryMismatch }
        service(resolver).use { navigation ->
            assertEquals(SourceLookupResult.Unavailable(MissingSourceReason.BINARY_ORIGIN_MISMATCH),
                navigation.locate(binary("selected/library.jar"), context(download = true)))
            assertEquals(0L, navigation.getStatistics()["archiveIndexes"])
        }
    }

    @Test
    fun `retired context takes precedence over a delayed transport failure`() = runBlocking {
        var current = true
        val resolver = RecordingResolver { current = false; VerifiedSourceArtifactResult.Failed }
        val held = SourceLookupContext(SourceContextIdentity("held"), SourceLookupPolicy.ALLOW_VERIFIED_DOWNLOADS) { current }
        service(resolver).use { navigation ->
            assertEquals(SourceLookupResult.Stale, navigation.locate(binary("selected/library.jar"), held))
        }
    }

    @Test
    fun `canonical unshaded core binary uses bundled sources offline without Maven metadata`() = runBlocking {
        val binary = Path.of(groovy.lang.GroovyObject::class.java.protectionDomain.codeSource.location.toURI())
        val catalog = BundledSourceCatalog()
        assertNotNull(catalog.component())
        val resolver = RecordingResolver { error("Exact canonical core sources must be local") }
        service(resolver).use { navigation ->
            val symbol = ResolvedExternalSymbol("groovy.transform.CompileStatic", SourceOrigin.Archive(binary))
            assertIs<SourceLookupResult.Located>(navigation.locate(symbol, context()))
            assertEquals(0, resolver.calls.get())
        }
    }

    @Test
    fun `privately changed same-version core binary never uses the canonical bundled sources`() = runBlocking {
        val runtime = Path.of(groovy.lang.GroovyObject::class.java.protectionDomain.codeSource.location.toURI())
        val binary = directory.resolve("private/groovy-4.0.33.jar")
        Files.createDirectories(binary.parent)
        Files.copy(runtime, binary)
        Files.write(binary, byteArrayOf(1), java.nio.file.StandardOpenOption.APPEND)
        val resolver = RecordingResolver { VerifiedSourceArtifactResult.BinaryMismatch }
        service(resolver).use { navigation ->
            val symbol = ResolvedExternalSymbol("groovy.transform.CompileStatic", SourceOrigin.Archive(binary, COORDINATES))
            assertEquals(SourceLookupResult.Unavailable(MissingSourceReason.BINARY_ORIGIN_MISMATCH), navigation.locate(symbol, context(download = true)))
            assertEquals(digest(binary), resolver.lastBinaryDigest)
            assertEquals(0L, navigation.getStatistics()["archiveIndexes"])
        }
    }

    @Test
    fun `invalid UTF8 in an otherwise valid Java comment fails before parsing or publishing a source URI`() = runBlocking {
        val symbol = binary("selected/library.jar")
        val malformed = "package sample; /* ".toByteArray(Charsets.UTF_8) +
            byteArrayOf(0xC3.toByte(), 0x28) + " */ public @interface Anno {}".toByteArray(Charsets.UTF_8)
        sourceJar(directory.resolve("selected/library-sources.jar"), malformed)
        val parsers = AtomicInteger()
        val presentations = AtomicInteger()
        SourceNavigationService(
            sourceResolver = RecordingResolver(),
            sourceCacheRoot = directory.resolve("managed"),
            javaSourceInspector = JavaSourceInspector { parsers.incrementAndGet(); JavaParser() },
            sourcePresentation = SourcePresentation {
                presentations.incrementAndGet()
                error("Malformed UTF8 must never publish a source view")
            },
        ).use { navigation ->
            repeat(2) {
                assertEquals(SourceLookupResult.Failed(SourceFailure.IO_FAILURE), navigation.locate(symbol, context()))
            }
            assertEquals(0L, navigation.getStatistics()["declarationInspections"])
        }
        assertEquals(0, parsers.get())
        assertEquals(0, presentations.get())
    }

    private fun service(resolver: SourceArtifactResolver = RecordingResolver()) = SourceNavigationService(
        sourceResolver = resolver,
        sourceCacheRoot = directory.resolve("managed"),
    )

    private fun binary(relative: String, coordinates: ResolvedArtifactCoordinates? = COORDINATES): ResolvedExternalSymbol {
        val path = directory.resolve(relative)
        Files.createDirectories(path.parent)
        Files.writeString(path, "selected binary")
        return ResolvedExternalSymbol("sample.Anno", SourceOrigin.Archive(path, coordinates))
    }

    private fun sourceJar(path: Path, content: String): Path = sourceJar(path, content.toByteArray(Charsets.UTF_8))

    private fun sourceJar(path: Path, content: ByteArray): Path {
        Files.createDirectories(path.parent)
        JarOutputStream(Files.newOutputStream(path)).use { jar ->
            jar.putNextEntry(JarEntry("sample/Anno.java"))
            jar.write(content)
            jar.closeEntry()
        }
        return path
    }

    private fun context(id: String = "context", download: Boolean = false) = SourceLookupContext(
        SourceContextIdentity(id),
        if (download) SourceLookupPolicy.ALLOW_VERIFIED_DOWNLOADS else SourceLookupPolicy.LOCAL_ONLY,
    ) { true }

    private fun digest(path: Path): String = Files.newInputStream(path).use { copyAndDigest(it, 64L * 1024 * 1024) }

    private class RecordingResolver(
        private val resolve: suspend (Int) -> VerifiedSourceArtifactResult = { VerifiedSourceArtifactResult.NotAvailable },
    ) : SourceArtifactResolver, VerifiedSourceArtifactResolver {
        override val cacheDir: Path = Path.of("unused-test-resolver-cache")
        val calls = AtomicInteger()
        var lastCoordinates: ResolvedArtifactCoordinates? = null
        var lastAllowDownload: Boolean? = null
        var lastBinaryDigest: String? = null
        override suspend fun resolveVerifiedSourceArtifact(request: VerifiedSourceArtifactRequest): VerifiedSourceArtifactResult {
            lastCoordinates = request.coordinates
            lastBinaryDigest = request.selectedBinarySha256
            lastAllowDownload = request.allowDownload
            return resolve(calls.incrementAndGet())
        }
        override suspend fun resolveSourceJar(groupId: String, artifactId: String, version: String): Path? = error("Legacy guessed-coordinate resolver must not run")
        override fun isSourcesCached(groupId: String, artifactId: String, version: String) = false
    }

    companion object {
        private val COORDINATES = ResolvedArtifactCoordinates("producer.exact", "artifact", "7.3")
        private const val JAVA_SOURCE = "package sample;\n@Deprecated\npublic @interface Anno {}"
    }
}
