// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibrarySourceLoaderTest {

    @TempDir
    lateinit var tempDir: Path

    private fun sourcesJar(
        fileName: String = "lib-sources.jar",
        entries: Map<String, String> = mapOf("vars/hello.groovy" to "def call() {}"),
    ): Path {
        val jar = tempDir.resolve(fileName)
        JarOutputStream(Files.newOutputStream(jar)).use { out ->
            entries.forEach { (name, content) ->
                out.putNextEntry(JarEntry(name))
                out.write(content.toByteArray())
                out.closeEntry()
            }
        }
        return jar
    }

    private fun library(name: String, archive: Path = sourcesJar()) =
        SharedLibrary(name = name, jar = "unused.jar", sourcesJar = archive.toString())

    @Test
    fun `a normal library name extracts inside the extraction directory`() {
        LibrarySourceLoader().use { loader ->
            val extracted = assertNotNull(loader.extractSources(library("my-lib")))

            assertTrue(Files.isRegularFile(extracted.resolve("vars/hello.groovy")))
        }
    }

    @Test
    fun `same-name libraries use their own source artifacts`() {
        val firstArchive = sourcesJar("first.jar", mapOf("vars/hello.groovy" to "first"))
        val secondArchive = sourcesJar("second.jar", mapOf("vars/hello.groovy" to "second"))

        LibrarySourceLoader().use { loader ->
            val first = assertNotNull(loader.extractSources(library("lib", firstArchive)))
            val second = assertNotNull(loader.extractSources(library("lib", secondArchive)))

            assertNotEquals(first, second)
            assertEquals("first", Files.readString(first.resolve("vars/hello.groovy")))
            assertEquals("second", Files.readString(second.resolve("vars/hello.groovy")))
            assertEquals(setOf(first, second), loader.getExtractedSourceRoots().toSet())
            assertEquals(first, loader.extractSources(library("lib", firstArchive.parent.resolve("./first.jar"))))
        }
    }

    @Test
    fun `workspace source roots include both configured archives with the same library name`() {
        val first = sourcesJar("first.jar", mapOf("vars/hello.groovy" to "first"))
        val second = sourcesJar("second.jar", mapOf("vars/hello.groovy" to "second"))
        val configuration = JenkinsConfiguration(
            sharedLibraries = listOf(library("lib", first), library("lib", second)),
        )
        val manager = JenkinsWorkspaceManager(configuration, tempDir)
        val roots = manager.getLibrarySourceRoots()

        assertEquals(2, roots.size)
        assertEquals(setOf("first", "second"), roots.map { Files.readString(it.resolve("vars/hello.groovy")) }.toSet())
    }

    @Test
    fun `deleting an artifact withdraws all aliases of its completed root`() {
        val archive = sourcesJar()
        val first = library("first", archive)
        val second = library("second", archive)

        LibrarySourceLoader().use { loader ->
            val root = assertNotNull(loader.extractSources(first))
            assertEquals(root, loader.extractSources(second))

            Files.delete(archive)
            assertNull(loader.extractSources(first))
            assertTrue(loader.getExtractedSourceRoots().isEmpty())
            assertTrue(Files.isRegularFile(root.resolve("vars/hello.groovy")))
        }
    }

    @Test
    fun `removing a symlink alias preserves the canonical artifact root`() {
        val archive = sourcesJar()
        val symlink = tempDir.resolve("alias.jar")
        val linked = runCatching { Files.createSymbolicLink(symlink, archive) }.isSuccess
        assumeTrue(linked, "symbolic links are unavailable")
        val canonical = library("canonical", archive)
        val alias = library("alias", symlink)

        LibrarySourceLoader().use { loader ->
            val root = assertNotNull(loader.extractSources(canonical))
            assertEquals(root, loader.extractSources(alias))

            Files.delete(symlink)
            assertNull(loader.extractSources(alias))
            assertEquals(listOf(root), loader.getExtractedSourceRoots())
            assertEquals(root, loader.extractSources(canonical))
            assertTrue(Files.isRegularFile(root.resolve("vars/hello.groovy")))
        }
    }

    @Test
    fun `clearing extracted sources preserves the private temporary directory permissions`() {
        val configured = library("lib")
        LibrarySourceLoader().use { loader ->
            val first = assertNotNull(loader.extractSources(configured))
            val parent = first.parent
            assumeTrue(Files.getFileStore(parent).supportsFileAttributeView("posix"), "POSIX permissions unavailable")
            val privatePermissions = PosixFilePermissions.fromString("rwx------")
            assertEquals(privatePermissions, Files.getPosixFilePermissions(parent))

            loader.clearExtractedSources()
            assertFalse(Files.exists(first))
            assertTrue(loader.getExtractedSourceRoots().isEmpty())
            val second = assertNotNull(loader.extractSources(configured))
            assertEquals(parent, second.parent)
            assertEquals(privatePermissions, Files.getPosixFilePermissions(second.parent))
        }
    }

    @Test
    fun `recreating an externally purged extraction directory preserves private permissions`() {
        val configured = library("lib")
        LibrarySourceLoader().use { loader ->
            val first = assertNotNull(loader.extractSources(configured))
            val parent = first.parent
            val sibling = assertNotNull(loader.extractSources(library("sibling", sourcesJar("other.jar"))))
            assertEquals(parent, sibling.parent)
            assumeTrue(Files.getFileStore(parent).supportsFileAttributeView("posix"), "POSIX permissions unavailable")
            val privatePermissions = PosixFilePermissions.fromString("rwx------")
            assertEquals(privatePermissions, Files.getPosixFilePermissions(parent))

            Files.walk(parent).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
            }

            val second = assertNotNull(loader.extractSources(configured))
            assertNotEquals(parent, second.parent)
            assertTrue(Files.notExists(parent))
            assertEquals(privatePermissions, Files.getPosixFilePermissions(second.parent))
            assertTrue(Files.isRegularFile(second.resolve("vars/hello.groovy")))
            assertEquals(listOf(second), loader.getExtractedSourceRoots())
        }
    }

    @Test
    fun `a purged extraction directory withdraws all roots even when the next archive exceeds the size limit`() {
        val small = sourcesJar("small.jar")
        val oversized = sourcesJar(
            "oversized.jar",
            mapOf("vars/large.groovy" to (1..256).joinToString(",") { it.toString() }),
        )
        val maxBytes = Files.size(small)
        assertTrue(Files.size(oversized) > maxBytes)

        LibrarySourceLoader(LibrarySourceLoader.Limits(maxArchiveBytes = maxBytes)).use { loader ->
            val root = assertNotNull(loader.extractSources(library("small", small)))
            val parent = root.parent
            Files.walk(parent).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
            }

            assertNull(loader.extractSources(library("oversized", oversized)))
            assertTrue(loader.getExtractedSourceRoots().isEmpty())
            assertTrue(Files.notExists(parent))
        }
    }

    @Test
    fun `an externally removed completed root is extracted again`() {
        val archive = sourcesJar()
        val configured = library("lib", archive)

        LibrarySourceLoader().use { loader ->
            val first = assertNotNull(loader.extractSources(configured))
            Files.walk(first).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
            }

            val second = assertNotNull(loader.extractSources(configured))
            assertNotEquals(first, second)
            assertTrue(Files.isRegularFile(second.resolve("vars/hello.groovy")))
            assertEquals(listOf(second), loader.getExtractedSourceRoots())
        }
    }

    @Test
    fun `nested library names publish their own roots without overlap`() {
        val firstArchive = sourcesJar("first.jar", mapOf("vars/hello.groovy" to "first"))
        val secondArchive = sourcesJar("second.jar", mapOf("vars/hello.groovy" to "second"))

        LibrarySourceLoader().use { loader ->
            val first = assertNotNull(loader.extractSources(library("team", firstArchive)))
            val second = assertNotNull(loader.extractSources(library("team/child", secondArchive)))

            assertFalse(second.startsWith(first))
            assertEquals(setOf(first, second), loader.getExtractedSourceRoots().toSet())
        }
    }

    @Test
    fun `replacement artifacts publish a new root while old readers retain their files`() {
        val archive = sourcesJar(entries = mapOf("vars/hello.groovy" to "first"))
        val library = library("lib", archive)

        LibrarySourceLoader().use { loader ->
            val first = assertNotNull(loader.extractSources(library))
            val initialStamp = Files.getLastModifiedTime(archive)
            sourcesJar(entries = mapOf("vars/hello.groovy" to "second version with different size"))
            Files.setLastModifiedTime(archive, FileTime.fromMillis(initialStamp.toMillis() + 2_000))
            val second = assertNotNull(loader.extractSources(library))

            assertNotEquals(first, second)
            assertEquals("first", Files.readString(first.resolve("vars/hello.groovy")))
            assertEquals("second version with different size", Files.readString(second.resolve("vars/hello.groovy")))
            assertEquals(listOf(second), loader.getExtractedSourceRoots())
            assertEquals(second, loader.extractSources(library))

            // A broken replacement cannot leave the previous version advertised as current.
            Files.writeString(archive, "not a JAR")
            assertNull(loader.extractSources(library))
            assertTrue(loader.getExtractedSourceRoots().isEmpty())
            assertTrue(Files.isRegularFile(second.resolve("vars/hello.groovy")))

            sourcesJar(entries = mapOf("vars/hello.groovy" to "fixed"))
            val fixed = assertNotNull(loader.extractSources(library))
            assertEquals("fixed", Files.readString(fixed.resolve("vars/hello.groovy")))
            assertEquals(listOf(fixed), loader.getExtractedSourceRoots())

            Files.delete(archive)
            assertNull(loader.extractSources(library))
            assertTrue(loader.getExtractedSourceRoots().isEmpty())
            assertTrue(Files.isRegularFile(fixed.resolve("vars/hello.groovy")))
        }
    }

    @Test
    fun `failed extraction cannot remove another artifact and a corrected retry succeeds`() {
        val goodArchive = sourcesJar("good.jar")
        val brokenArchive = sourcesJar(
            "broken.jar",
            linkedMapOf("vars/hello.groovy" to "first", "vars/./hello.groovy" to "duplicate"),
        )

        LibrarySourceLoader().use { loader ->
            val good = assertNotNull(loader.extractSources(library("lib", goodArchive)))
            val failed = library("lib", brokenArchive)
            assertNull(loader.extractSources(failed))
            assertEquals(listOf(good), loader.getExtractedSourceRoots())
            assertTrue(Files.isRegularFile(good.resolve("vars/hello.groovy")))
            assertEquals(setOf(good), Files.list(good.parent).use { it.toList().toSet() })

            sourcesJar("broken.jar", mapOf("vars/hello.groovy" to "fixed"))
            val corrected = assertNotNull(loader.extractSources(failed))
            assertNotEquals(good, corrected)
            assertEquals("fixed", Files.readString(corrected.resolve("vars/hello.groovy")))
            assertEquals(setOf(good, corrected), loader.getExtractedSourceRoots().toSet())
        }
    }

    @Test
    fun `simulated archive signature failure cleans up only the failed extraction`() {
        assertMalformedArchiveFailure(SecurityException("simulated signature failure"))
    }

    @Test
    fun `simulated archive decoding failure cleans up only the failed extraction`() {
        assertMalformedArchiveFailure(IllegalArgumentException("simulated decoding failure"))
    }

    private fun assertMalformedArchiveFailure(failure: RuntimeException) {
        val good = library("good", sourcesJar("good.jar"))
        val suspect = library("suspect", sourcesJar("suspect.jar"))
        var reject = false
        LibrarySourceLoader(
            limits = LibrarySourceLoader.Limits(),
            // Inject the exception after a write to test cleanup without depending on JDK-specific archive errors.
            afterSourceExtracted = { if (reject) throw failure },
        ).use { loader ->
            val existing = assertNotNull(loader.extractSources(good))
            reject = true
            assertNull(loader.extractSources(suspect), failure.message)
            assertEquals(listOf(existing), loader.getExtractedSourceRoots())
            assertEquals(setOf(existing), Files.list(existing.parent).use { it.toList().toSet() })
            assertTrue(Files.isRegularFile(existing.resolve("vars/hello.groovy")))

            reject = false
            val retry = assertNotNull(loader.extractSources(suspect))
            assertEquals(setOf(existing, retry), loader.getExtractedSourceRoots().toSet())
        }
    }

    @Test
    fun `a source archive revision during extraction is refused and a retry succeeds`() {
        val archive = sourcesJar("changing.jar")
        val initialStamp = Files.getLastModifiedTime(archive)
        val changed = library("changed", archive)
        val other = library("other", sourcesJar("other.jar"))
        var mutateRevision = false

        LibrarySourceLoader(
            limits = LibrarySourceLoader.Limits(),
            afterSourceExtracted = {
                if (mutateRevision) {
                    Files.setLastModifiedTime(archive, FileTime.fromMillis(initialStamp.toMillis() + 2_000))
                }
            },
        ).use { loader ->
            val sibling = assertNotNull(loader.extractSources(other))
            mutateRevision = true
            assertNull(loader.extractSources(changed))
            assertNotEquals(initialStamp, Files.getLastModifiedTime(archive))
            assertEquals(listOf(sibling), loader.getExtractedSourceRoots())
            assertEquals(setOf(sibling), Files.list(sibling.parent).use { it.toList().toSet() })

            mutateRevision = false
            val retry = assertNotNull(loader.extractSources(changed))
            assertTrue(Files.isRegularFile(retry.resolve("vars/hello.groovy")))
            assertEquals(setOf(sibling, retry), loader.getExtractedSourceRoots().toSet())
        }
    }

    @Test
    fun `interrupting extraction preserves the interrupt and cleans the incomplete root`() {
        val interrupted = library("interrupted", sourcesJar("interrupted.jar"))
        val other = library("other", sourcesJar("other.jar"))
        var interrupt = false

        LibrarySourceLoader(
            limits = LibrarySourceLoader.Limits(),
            afterSourceExtracted = { if (interrupt) Thread.currentThread().interrupt() },
        ).use { loader ->
            val sibling = assertNotNull(loader.extractSources(other))
            assertFalse(Thread.currentThread().isInterrupted, "test thread must start without an interrupt")
            try {
                interrupt = true
                assertNull(loader.extractSources(interrupted))
                assertTrue(Thread.currentThread().isInterrupted)
            } finally {
                // Clear only the interrupt this test injected before performing any further I/O or assertions.
                Thread.interrupted()
            }
            assertEquals(listOf(sibling), loader.getExtractedSourceRoots())
            assertEquals(setOf(sibling), Files.list(sibling.parent).use { it.toList().toSet() })

            interrupt = false
            val retry = assertNotNull(loader.extractSources(interrupted))
            assertTrue(Files.isRegularFile(retry.resolve("vars/hello.groovy")))
            assertEquals(setOf(sibling, retry), loader.getExtractedSourceRoots().toSet())
        }
    }

    @Test
    fun `concurrent callers and root enumeration cannot observe a partial extraction`() {
        val archive = sourcesJar(
            entries = linkedMapOf("vars/first.groovy" to "first", "vars/second.groovy" to "second"),
        )
        val library = library("lib", archive)
        val firstWritten = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            LibrarySourceLoader(
                limits = LibrarySourceLoader.Limits(),
                afterSourceExtracted = { path ->
                    if (path.fileName.toString() == "first.groovy") {
                        firstWritten.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                },
            ).use { loader ->
                val first = executor.submit<Path?> { loader.extractSources(library) }
                try {
                    assertTrue(firstWritten.await(10, TimeUnit.SECONDS))
                    val second = executor.submit<Path> {
                        secondStarted.countDown()
                        val root = assertNotNull(loader.extractSources(library))
                        assertTrue(Files.isRegularFile(root.resolve("vars/second.groovy")))
                        root
                    }
                    assertTrue(secondStarted.await(10, TimeUnit.SECONDS))
                    assertTrue(loader.getExtractedSourceRoots().isEmpty())
                    release.countDown()

                    val root = assertNotNull(first.get(10, TimeUnit.SECONDS))
                    assertEquals(root, second.get(10, TimeUnit.SECONDS))
                    assertTrue(Files.isRegularFile(root.resolve("vars/first.groovy")))
                    assertTrue(Files.isRegularFile(root.resolve("vars/second.groovy")))
                    assertEquals(listOf(root), loader.getExtractedSourceRoots())
                } finally {
                    release.countDown()
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `archive limits refuse compressed size entry count and actual source bytes`() {
        val archive = sourcesJar(
            entries = linkedMapOf("vars/first.groovy" to "1234", "src/Second.java" to "5678", "README" to "ignored"),
        )
        val oversized = library("lib", archive)
        val limits = listOf(
            LibrarySourceLoader.Limits(maxArchiveBytes = Files.size(archive) - 1),
            LibrarySourceLoader.Limits(maxEntries = 2),
            LibrarySourceLoader.Limits(maxEntryBytes = 3),
            LibrarySourceLoader.Limits(maxTotalBytes = 7),
        )

        val small = library("small", sourcesJar("small.jar", mapOf("tiny.groovy" to "x")))
        limits.forEach { limit ->
            LibrarySourceLoader(limit).use { loader ->
                val sibling = assertNotNull(loader.extractSources(small))
                assertNull(loader.extractSources(oversized), "Expected limit rejection: $limit")
                assertEquals(listOf(sibling), loader.getExtractedSourceRoots())
                assertEquals(setOf(sibling), Files.list(sibling.parent).use { it.toList().toSet() })
            }
        }

        LibrarySourceLoader(
            LibrarySourceLoader.Limits(
                maxArchiveBytes = Files.size(archive),
                maxEntries = 3,
                maxEntryBytes = 4,
                maxTotalBytes = 8,
            ),
        ).use { loader ->
            val root = assertNotNull(loader.extractSources(oversized))
            assertEquals("1234", Files.readString(root.resolve("vars/first.groovy")))
            assertEquals("5678", Files.readString(root.resolve("src/Second.java")))
            assertFalse(Files.exists(root.resolve("README")))
        }
    }

    @Test
    fun `escaping source entries are ignored without publishing outside the completed root`() {
        val marker = "gvy-escaped-${tempDir.fileName}.groovy"
        val archive = sourcesJar(entries = mapOf("../$marker" to "escape", "vars/hello.groovy" to "safe"))

        LibrarySourceLoader().use { loader ->
            val root = assertNotNull(loader.extractSources(library("lib", archive)))
            assertFalse(Files.exists(root.parent.resolve(marker)))
            assertEquals("safe", Files.readString(root.resolve("vars/hello.groovy")))
            assertEquals(listOf(root), loader.getExtractedSourceRoots())
        }
    }

    @Test
    fun `close clears published roots and prevents extraction or clear from reopening the loader`() {
        val library = library("lib")
        LibrarySourceLoader().use { loader ->
            val root = assertNotNull(loader.extractSources(library))
            loader.close()
            loader.close()
            loader.clearExtractedSources()

            assertFalse(Files.exists(root.parent))
            assertTrue(loader.getExtractedSourceRoots().isEmpty())
            assertNull(loader.extractSources(library))
        }
    }

    @Test
    fun `an absolute library name is refused and creates nothing`() {
        val outside = tempDir.resolve("outside-absolute")

        LibrarySourceLoader().use { loader ->
            assertNull(loader.extractSources(library(outside.toString())))
        }

        assertFalse(Files.exists(outside))
    }

    @Test
    fun `a library name that climbs out of the extraction directory is refused`() {
        // The extraction directory is a direct child of the system temp directory, so `../<name>` is its sibling.
        val name = "gvy-escaped-${java.util.UUID.randomUUID()}"
        val sibling = Path.of(System.getProperty("java.io.tmpdir")).resolve(name)
        try {
            LibrarySourceLoader().use { loader ->
                assertNull(loader.extractSources(library("../$name")))
                assertNull(loader.extractSources(library("a/../../$name")))
            }
            assertFalse(Files.exists(sibling))
        } finally {
            sibling.toFile().deleteRecursively()
        }
    }

    @Test
    fun `empty, dot and NUL library names are refused`() {
        LibrarySourceLoader().use { loader ->
            assertNull(loader.extractSources(library("")))
            assertNull(loader.extractSources(library(".")))
            assertNull(loader.extractSources(library("lib\u0000name")))
        }
    }

    @Test
    fun `confinement helper accepts only strictly nested relative values`() {
        val base = tempDir.resolve("base")

        assertEquals(base.resolve("a/b"), resolveConfined(base, "a/b"))
        assertNull(resolveConfined(base, ""))
        assertNull(resolveConfined(base, "."))
        assertNull(resolveConfined(base, "a/.."))
        assertNull(resolveConfined(base, ".."))
        assertNull(resolveConfined(base, tempDir.resolve("elsewhere").toString()))
        assertNull(resolveConfined(base, "..."))
        assertNull(resolveConfined(base, "a/name. "))
        assertEquals(base.resolve("lib@1.0"), resolveConfined(base, "lib@1.0"))
    }

    @Test
    fun `confinement holds for a relative base`() {
        val base = Path.of("..")

        assertNull(resolveConfined(base, "../x"))
        assertEquals(base.toAbsolutePath().normalize().resolve("x"), resolveConfined(base, "x"))
    }
}
