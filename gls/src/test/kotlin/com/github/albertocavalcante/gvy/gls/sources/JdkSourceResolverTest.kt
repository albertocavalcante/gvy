// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Tests for JdkSourceResolver.
 *
 * ## Test Strategy
 *
 * **Unit Tests (hermetic, always run):**
 * - URI parsing tests use no external dependencies
 * - All file operations use @TempDir for isolation
 *
 * **Integration Tests (conditional, require JDK src.zip):**
 * - Tests that extract from real src.zip use @EnabledIf("hasSrcZip")
 * - These verify real-world behavior but gracefully skip if src.zip is unavailable
 * - CI environments (GitHub Actions) typically have JDK with src.zip
 *
 * This follows Bazel-style sandboxing principles:
 * - Tests never read from or write to user's home directory
 * - All state is isolated in temporary directories
 * - Tests are deterministic and reproducible
 */
class JdkSourceResolverTest {

    companion object {
        /**
         * Static check for src.zip availability.
         * Used by @EnabledIf annotations for conditional test execution.
         */
        @JvmStatic
        fun hasSrcZip(): Boolean {
            // Create a temporary resolver just to check for src.zip
            return JdkSourceResolver().findSrcZip() != null
        }
    }

    @TempDir
    lateinit var tempDir: Path

    private lateinit var resolver: JdkSourceResolver

    @BeforeEach
    fun setUp() {
        // Use temp directory for JDK source extraction to avoid polluting user's cache
        val jdkSourceDir = tempDir.resolve("jdk-sources")
        resolver = JdkSourceResolver(jdkSourceDir = jdkSourceDir)
    }

    @Nested
    inner class ParseJrtUriTest {

        @Test
        fun `parses java_base module Date class correctly`() {
            val uri = URI.create("jrt:/java.base/java/util/Date.class")
            val result = resolver.parseJrtUri(uri)

            assertNotNull(result)
            assertEquals("java.base", result!!.first)
            assertEquals("java/util/Date", result.second)
        }

        @Test
        fun `parses java_base module SimpleDateFormat correctly`() {
            val uri = URI.create("jrt:/java.base/java/text/SimpleDateFormat.class")
            val result = resolver.parseJrtUri(uri)

            assertNotNull(result)
            assertEquals("java.base", result!!.first)
            assertEquals("java/text/SimpleDateFormat", result.second)
        }

        @Test
        fun `parses java_sql module Connection correctly`() {
            val uri = URI.create("jrt:/java.sql/java/sql/Connection.class")
            val result = resolver.parseJrtUri(uri)

            assertNotNull(result)
            assertEquals("java.sql", result!!.first)
            assertEquals("java/sql/Connection", result.second)
        }

        @Test
        fun `parses java_xml module DocumentBuilder correctly`() {
            val uri = URI.create("jrt:/java.xml/javax/xml/parsers/DocumentBuilder.class")
            val result = resolver.parseJrtUri(uri)

            assertNotNull(result)
            assertEquals("java.xml", result!!.first)
            assertEquals("javax/xml/parsers/DocumentBuilder", result.second)
        }

        @Test
        fun `parses nested class URIs correctly`() {
            val uri = URI.create("jrt:/java.base/java/util/HashMap\$Entry.class")
            val result = resolver.parseJrtUri(uri)

            assertNotNull(result)
            assertEquals("java.base", result!!.first)
            assertEquals("java/util/HashMap\$Entry", result.second)
        }

        @Test
        fun `returns null for non-jrt scheme`() {
            val uri = URI.create("jar:file:///path/to/lib.jar!/com/example/Foo.class")
            val result = resolver.parseJrtUri(uri)

            assertNull(result)
        }

        @Test
        fun `returns null for file scheme`() {
            val uri = URI.create("file:///path/to/Source.java")
            val result = resolver.parseJrtUri(uri)

            assertNull(result)
        }

        @Test
        fun `returns null for malformed jrt URI without path separator`() {
            val uri = URI.create("jrt:/Date.class")
            val result = resolver.parseJrtUri(uri)

            // jrt:/Date.class splits into just ["Date.class"] - size < 2, returns null
            assertNull(result, "Malformed jrt: URI without module path separator should return null")
        }
    }

    @Nested
    inner class FindSrcZipTest {

        @Test
        fun `findSrcZip returns an existing regular file when present`() {
            val srcZip = resolver.findSrcZip()
            if (srcZip != null) {
                assertTrue(Files.isRegularFile(srcZip), "Detected src.zip should be a regular file: $srcZip")
            }
        }
    }

    @Nested
    inner class HermeticExtractionSafetyTest {

        private fun createSrcZip(vararg entries: Pair<String, String>): Path {
            val zipPath = tempDir.resolve("src-${System.nanoTime()}.zip")
            ZipOutputStream(Files.newOutputStream(zipPath)).use { zip ->
                entries.forEach { (name, content) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content.toByteArray())
                    zip.closeEntry()
                }
            }
            return zipPath
        }

        @Test
        fun `extracts from hermetic src zip and clearCache deletes extracted tree`(): Unit = runBlocking {
            val jdkDir = tempDir.resolve("hermetic-jdk")
            val srcZip = createSrcZip(
                "java.base/java/util/FakeDate.java" to """
                    package java.util;
                    /** Fake date doc. */
                    public class FakeDate {}
                """.trimIndent(),
            )
            val hermeticResolver = JdkSourceResolver(
                jdkSourceDir = jdkDir,
                srcZipLocator = { srcZip },
            )

            val result = hermeticResolver.resolveJdkSource(
                URI.create("jrt:/java.base/java/util/FakeDate.class"),
                "java.util.FakeDate",
            )
            assertTrue(result is SourceNavigator.SourceResult.SourceLocation) {
                "Expected SourceLocation but got: $result"
            }
            val location = result as SourceNavigator.SourceResult.SourceLocation
            assertEquals("java.util.FakeDate", location.className)
            assertTrue(Files.exists(jdkDir.resolve("java/util/FakeDate.java")))

            hermeticResolver.clearCache(deleteFiles = true)
            assertFalse(Files.exists(jdkDir))
            assertEquals(0, hermeticResolver.getStatistics()["cachedClasses"])
        }

        @Test
        fun `rejects className path traversal outside jdkSourceDir`(): Unit = runBlocking {
            val jdkDir = tempDir.resolve("safe-root")
            val srcZip = createSrcZip("java.base/java/util/Evil.java" to "class Evil {}")
            val hermeticResolver = JdkSourceResolver(
                jdkSourceDir = jdkDir,
                srcZipLocator = { srcZip },
            )

            val result = hermeticResolver.resolveJdkSource(
                URI.create("jrt:/java.base/java/util/Evil.class"),
                "../../escaped",
            )
            assertTrue(result is SourceNavigator.SourceResult.BinaryOnly)
            assertFalse(Files.exists(tempDir.resolve("escaped.java")))
            assertFalse(Files.exists(jdkDir))
        }

        @Test
        fun `rejects src zip entry exceeding maxEntryBytes without leaving temp files`(): Unit = runBlocking {
            val jdkDir = tempDir.resolve("bounded-jdk")
            val largeSource = "package java.util; public class Huge { /* ${"x".repeat(2048)} */ }"
            val srcZip = createSrcZip("java.base/java/util/Huge.java" to largeSource)
            val hermeticResolver = JdkSourceResolver(
                jdkSourceDir = jdkDir,
                maxEntryBytes = 128L,
                srcZipLocator = { srcZip },
            )

            val result = hermeticResolver.resolveJdkSource(
                URI.create("jrt:/java.base/java/util/Huge.class"),
                "java.util.Huge",
            )
            assertTrue(result is SourceNavigator.SourceResult.BinaryOnly)
            val targetDir = jdkDir.resolve("java/util")
            if (Files.exists(targetDir)) {
                val leftovers = Files.list(targetDir).use { it.toList() }
                assertEquals(emptyList<Path>(), leftovers)
            }
        }

        @Test
        fun `extractedSourceCache stays bounded by maxCachedClasses`(): Unit = runBlocking {
            val jdkDir = tempDir.resolve("bounded-cache-jdk")
            val srcZip = createSrcZip(
                "java.base/java/util/One.java" to "package java.util; public class One {}",
                "java.base/java/util/Two.java" to "package java.util; public class Two {}",
                "java.base/java/util/Three.java" to "package java.util; public class Three {}",
            )
            val bounded = JdkSourceResolver(
                jdkSourceDir = jdkDir,
                srcZipLocator = { srcZip },
                maxCachedClasses = 2,
            )

            listOf("One", "Two", "Three").forEach { simple ->
                val result = bounded.resolveJdkSource(
                    URI.create("jrt:/java.base/java/util/$simple.class"),
                    "java.util.$simple",
                )
                assertTrue(result is SourceNavigator.SourceResult.SourceLocation)
            }

            assertEquals(2, bounded.getStatistics()["cachedClasses"])
        }

        @Test
        fun `resolveJdkSource executes blocking zip extraction on ioDispatcher`(): Unit = runBlocking {
            val jdkDir = tempDir.resolve("io-dispatcher-jdk")
            val srcZip = createSrcZip(
                "java.base/java/util/IoCheck.java" to "package java.util; public class IoCheck {}",
            )
            val observedThread = AtomicReference<String>()
            val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "jdk-source-io-test")
            }
            try {
                val hermeticResolver = JdkSourceResolver(
                    jdkSourceDir = jdkDir,
                    srcZipLocator = {
                        observedThread.set(Thread.currentThread().name)
                        srcZip
                    },
                    ioDispatcher = ioExecutor.asCoroutineDispatcher(),
                )

                val result = hermeticResolver.resolveJdkSource(
                    URI.create("jrt:/java.base/java/util/IoCheck.class"),
                    "java.util.IoCheck",
                )

                assertTrue(result is SourceNavigator.SourceResult.SourceLocation)
                val threadName = observedThread.get().orEmpty()
                assertTrue(
                    threadName.startsWith("jdk-source-io-test"),
                    "Expected zip extraction on ioDispatcher thread, got: $threadName",
                )
            } finally {
                ioExecutor.shutdownNow()
            }
        }
    }

    @Nested
    inner class StatisticsTest {

        @Test
        fun `getStatistics returns expected keys`() {
            val stats = resolver.getStatistics()

            assertEquals(0, stats["cachedClasses"])
            assertNotNull(stats["jdkSourceDir"])
            assertNotNull(stats["srcZipLocation"])
        }
    }

    @Nested
    inner class ResolveJdkSourceIntegrationTest {

        /**
         * Check if src.zip is available on this system.
         * Must be in this inner class for @EnabledIf to find it.
         */
        fun hasSrcZip(): Boolean = JdkSourceResolverTest.hasSrcZip()

        @Test
        @EnabledIf("hasSrcZip")
        fun `resolveJdkSource returns line number for JDK class`(): Unit = runBlocking {
            val jrtUri = URI.create("jrt:/java.base/java/util/Date.class")

            val result = resolver.resolveJdkSource(jrtUri, "java.util.Date")

            assertTrue(result is SourceNavigator.SourceResult.SourceLocation) {
                "Expected SourceLocation but got: $result"
            }

            val location = result as SourceNavigator.SourceResult.SourceLocation
            assertNotNull(location.lineNumber) {
                "Line number should not be null for java.util.Date"
            }
            assertTrue(location.lineNumber!! > 0) {
                "Line number should be positive, got: ${location.lineNumber}"
            }
        }

        @Test
        @EnabledIf("hasSrcZip")
        fun `resolveJdkSource returns documentation for JDK class`(): Unit = runBlocking {
            val jrtUri = URI.create("jrt:/java.base/java/text/SimpleDateFormat.class")

            val result = resolver.resolveJdkSource(jrtUri, "java.text.SimpleDateFormat")

            assertTrue(result is SourceNavigator.SourceResult.SourceLocation) {
                "Expected SourceLocation but got: $result"
            }

            val location = result as SourceNavigator.SourceResult.SourceLocation
            assertNotNull(location.documentation) {
                "Documentation should not be null for SimpleDateFormat"
            }

            // SimpleDateFormat has rich Javadoc - check it contains expected content
            val doc = location.documentation!!
            assertTrue(doc.summary.isNotBlank() || doc.description.isNotBlank()) {
                "Documentation should have summary or description. Got: $doc"
            }
        }
    }
}
