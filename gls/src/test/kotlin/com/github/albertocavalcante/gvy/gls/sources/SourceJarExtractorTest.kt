// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceJarExtractorTest {

    @TempDir
    lateinit var tempDir: Path

    private lateinit var extractor: SourceJarExtractor

    @BeforeEach
    fun setup() {
        extractor = SourceJarExtractor(tempDir.resolve("extracted"))
    }

    @Test
    fun `extractAndIndex - extracts java files from source jar`() {
        val sourceJar = createTestSourceJar(
            "com/example/service/UserService.java" to "package com.example.service; class UserService {}",
            "com/example/model/User.java" to "package com.example.model; class User {}",
        )

        val index = extractor.extractAndIndex(sourceJar)

        assertEquals(2, index.size)
        assertTrue(index.containsKey("com.example.service.UserService"))
        assertTrue(index.containsKey("com.example.model.User"))

        // Verify files were extracted
        val userServicePath = index["com.example.service.UserService"]
        assertNotNull(userServicePath)
        assertTrue(Files.exists(userServicePath))
        assertTrue(Files.readString(userServicePath).contains("class UserService"))
    }

    @Test
    fun `extractAndIndex - extracts groovy files from source jar`() {
        val sourceJar = createTestSourceJar(
            "com/example/util/Helper.groovy" to "package com.example.util\nclass Helper {}",
        )

        val index = extractor.extractAndIndex(sourceJar)

        assertEquals(1, index.size)
        val helperPath = index["com.example.util.Helper"]
        assertNotNull(helperPath)
        assertTrue(helperPath.toString().endsWith("Helper.groovy"))
        assertTrue(Files.exists(helperPath))
        assertTrue(Files.readString(helperPath).contains("class Helper"))
    }

    @Test
    fun `extractAndIndex - caches results`() {
        val sourceJar = createTestSourceJar(
            "com/example/Test.java" to "package com.example; class Test {}",
        )

        val firstResult = extractor.extractAndIndex(sourceJar)
        val secondResult = extractor.extractAndIndex(sourceJar)

        // Should return same cached result
        assertEquals(firstResult, secondResult)
    }

    @Test
    fun `extractAndIndex - returns empty for nonexistent jar`() {
        val result = extractor.extractAndIndex(tempDir.resolve("nonexistent.jar"))
        assertTrue(result.isEmpty())
    }

    @Test
    fun `extractAndIndex - rejects zip slip entries`() {
        val sourceJar = createTestSourceJar(
            "../../evil.java" to "class Evil {}",
            "safe/Ok.java" to "package safe; class Ok {}",
        )

        val extractionRoot = tempDir.resolve("extracted")
        val outsidePath = extractionRoot.parent.resolve("evil.java")

        val index = extractor.extractAndIndex(sourceJar)

        assertTrue(index.containsKey("safe.Ok"))
        assertTrue(Files.exists(index["safe.Ok"]))
        assertTrue(Files.notExists(outsidePath))
    }

    @Test
    fun `findSourceForClass - finds extracted class`() {
        val sourceJar = createTestSourceJar(
            "org/jenkins/Step.java" to "package org.jenkins; class Step {}",
        )

        extractor.extractAndIndex(sourceJar)

        val found = extractor.findSourceForClass("org.jenkins.Step")
        assertNotNull(found)
        assertTrue(found.toString().endsWith("Step.java"))
    }

    @Test
    fun `findSourceForClass - handles inner classes`() {
        val sourceJar = createTestSourceJar(
            "org/example/Outer.java" to "package org.example; class Outer { class Inner {} }",
        )

        extractor.extractAndIndex(sourceJar)

        // Inner class should map to outer class source
        val found = extractor.findSourceForClass("org.example.Outer\$Inner")
        assertNotNull(found)
        assertTrue(found.toString().endsWith("Outer.java"))
    }

    @Test
    fun `findSourceForClass - returns null for unknown class`() {
        val result = extractor.findSourceForClass("com.unknown.Unknown")
        assertNull(result)
    }

    @Test
    fun `getStatistics - returns correct counts`() {
        val sourceJar = createTestSourceJar(
            "com/a/A.java" to "class A {}",
            "com/b/B.java" to "class B {}",
        )

        extractor.extractAndIndex(sourceJar)

        val stats = extractor.getStatistics()
        assertEquals(1, stats["extractedJars"])
        assertEquals(2, stats["indexedClasses"])
    }

    @Test
    fun `extractAndIndex - skips entries exceeding maxEntryBytes and respects maxTotalBytes`() {
        val boundedExtractor = SourceJarExtractor(
            extractionDir = tempDir.resolve("bounded"),
            maxEntryBytes = 64,
            maxTotalBytes = 90,
            maxEntries = 10,
        )
        val sourceJar = createTestSourceJar(
            "com/example/TooBig.java" to "class TooBig { /* ${"x".repeat(200)} */ }",
            "com/example/First.java" to "package com.example; class First { int a = 1; }",
            "com/example/Second.java" to "package com.example; class Second { int b = 2; }",
        )

        val index = boundedExtractor.extractAndIndex(sourceJar)

        assertFalse(index.containsKey("com.example.TooBig"), "Oversized entry should be skipped")
        assertTrue(index.containsKey("com.example.First"), "First small entry within budget should be extracted")
        assertFalse(
            index.containsKey("com.example.Second"),
            "Second entry exceeding remaining total budget should be skipped",
        )
    }

    @Test
    fun `extractAndIndex - stops after maxEntries`() {
        val boundedExtractor = SourceJarExtractor(
            extractionDir = tempDir.resolve("bounded-count"),
            maxEntries = 2,
        )
        val sourceJar = createTestSourceJar(
            "com/example/One.java" to "class One {}",
            "com/example/Two.java" to "class Two {}",
            "com/example/Three.java" to "class Three {}",
        )

        val index = boundedExtractor.extractAndIndex(sourceJar)

        assertEquals(2, index.size)
    }

    @Test
    fun `extractAndIndex - isolates same-named jars from different directories`() {
        val dirA = Files.createDirectories(tempDir.resolve("v1"))
        val dirB = Files.createDirectories(tempDir.resolve("v2"))
        val jarA = createTestSourceJarAt(
            dirA.resolve("lib-sources.jar"),
            "com/example/Api.java" to "class Api { int v = 1; }",
        )
        val jarB = createTestSourceJarAt(
            dirB.resolve("lib-sources.jar"),
            "com/example/Api.java" to "class Api { int v = 2; }",
        )

        val pathA = assertNotNull(extractor.extractAndIndex(jarA)["com.example.Api"])
        val pathB = assertNotNull(extractor.extractAndIndex(jarB)["com.example.Api"])

        assertNotEquals(pathA, pathB)
        assertTrue(Files.readString(pathA).contains("v = 1"))
        assertTrue(Files.readString(pathB).contains("v = 2"))
    }

    @Test
    fun `extractAndIndex - concurrent extraction of the same jar does not corrupt files`() {
        val expectedContent = "package com.example;\nclass ConcurrentTarget {\n${"    int x = 1;\n".repeat(40)}}\n"
        val sourceJar = createTestSourceJar("com/example/ConcurrentTarget.java" to expectedContent)

        val workers = 8
        val barrier = CyclicBarrier(workers)
        val results = CopyOnWriteArrayList<Map<String, Path>>()
        val errors = CopyOnWriteArrayList<Throwable>()

        val threads = List(workers) {
            thread(name = "extract-worker-$it") {
                try {
                    barrier.await(10, TimeUnit.SECONDS)
                    val index = extractor.extractAndIndex(sourceJar)
                    val extracted = assertNotNull(index["com.example.ConcurrentTarget"])
                    assertEquals(expectedContent, Files.readString(extracted))
                    results.add(index)
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }
        }
        threads.forEach { it.join(15_000) }
        assertTrue(threads.none { it.isAlive }, "All extraction threads should finish")
        assertTrue(errors.isEmpty(), "Unexpected concurrent extraction errors: $errors")
        assertEquals(workers, results.size)
    }

    @Test
    fun `clearCache - deletes extracted files when requested`() {
        val sourceJar = createTestSourceJar("com/example/CleanMe.java" to "class CleanMe {}")
        val extracted = assertNotNull(extractor.extractAndIndex(sourceJar)["com.example.CleanMe"])
        assertTrue(Files.exists(extracted))

        extractor.clearCache(deleteFiles = true)

        assertFalse(Files.exists(extracted))
        assertNull(extractor.findSourceForClass("com.example.CleanMe"))
        assertEquals(0, extractor.getStatistics()["extractedJars"])
    }

    @Test
    fun `extraction and class caches stay bounded by configured LRU caps`() {
        val bounded = SourceJarExtractor(
            extractionDir = tempDir.resolve("bounded-lru"),
            maxCachedJars = 2,
            maxCachedClasses = 3,
        )
        (1..4).forEach { idx ->
            val jar = createTestSourceJarAt(
                tempDir.resolve("lib-$idx-sources.jar"),
                "com/example/C${idx}a.java" to "class C${idx}a {}",
                "com/example/C${idx}b.java" to "class C${idx}b {}",
            )
            bounded.extractAndIndex(jar)
        }

        val stats = bounded.getStatistics()
        assertEquals(2, stats["extractedJars"])
        assertEquals(3, stats["indexedClasses"])
    }

    @Test
    fun `extractClass - extracts only the requested entry and leaves sibling entries unextracted`() {
        val sourceJar = createTestSourceJar(
            "com/example/Target.java" to "package com.example; public class Target {}",
            "com/example/SiblingOne.java" to "package com.example; public class SiblingOne {}",
            "com/example/SiblingTwo.groovy" to "package com.example\nclass SiblingTwo {}",
        )

        val extracted = assertNotNull(extractor.extractClass(sourceJar, "com.example.Target"))

        assertTrue(Files.exists(extracted))
        assertEquals("package com.example; public class Target {}", Files.readString(extracted))
        val extractedFiles = Files.walk(tempDir.resolve("extracted")).use { stream ->
            stream.filter { Files.isRegularFile(it) }.toList()
        }
        assertEquals(1, extractedFiles.size, "Only the requested entry should be extracted: $extractedFiles")
        assertTrue(extractedFiles.single().toString().endsWith("Target.java"))
    }

    @Test
    fun `extractClass - resolves inner classes to outer source entry lazily`() {
        val sourceJar = createTestSourceJar(
            "com/example/Outer.java" to "package com.example; public class Outer { class Inner {} }",
            "com/example/Other.java" to "package com.example; public class Other {}",
        )

        val extracted = assertNotNull(extractor.extractClass(sourceJar, "com.example.Outer\$Inner"))

        assertTrue(extracted.toString().endsWith("Outer.java"))
        val extractedFiles = Files.walk(tempDir.resolve("extracted")).use { stream ->
            stream.filter { Files.isRegularFile(it) }.toList()
        }
        assertEquals(1, extractedFiles.size)
    }

    @Test
    fun `extractClass and extractEntry - reject zip slip entries`() {
        val sourceJar = createTestSourceJar(
            "../escape.java" to "class Escape {}",
            "com/example/Safe.java" to "package com.example; class Safe {}",
        )

        val escapeByEntry = extractor.extractEntry(sourceJar, "../escape.java")
        val escapeByClass = extractor.extractClass(sourceJar, "../escape")

        assertNull(escapeByEntry)
        assertNull(escapeByClass)
        assertTrue(Files.notExists(tempDir.resolve("escape.java")))
        assertTrue(Files.notExists(tempDir.resolve("extracted").resolve("escape.java")))
    }

    @Test
    fun `extractClass - concurrent extraction of the same entry does not corrupt file`() {
        val expectedContent = "package com.example;\nclass ConcurrentSingle {\n${"    int v = 1;\n".repeat(40)}}\n"
        val sourceJar = createTestSourceJar(
            "com/example/ConcurrentSingle.java" to expectedContent,
            "com/example/Unrequested.java" to "package com.example; class Unrequested {}",
        )

        val workers = 8
        val barrier = CyclicBarrier(workers)
        val results = CopyOnWriteArrayList<Path>()
        val errors = CopyOnWriteArrayList<Throwable>()

        val threads = List(workers) {
            thread(name = "single-extract-worker-$it") {
                try {
                    barrier.await(10, TimeUnit.SECONDS)
                    val path = assertNotNull(extractor.extractClass(sourceJar, "com.example.ConcurrentSingle"))
                    assertEquals(expectedContent, Files.readString(path))
                    results.add(path)
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }
        }
        threads.forEach { it.join(15_000) }
        assertTrue(threads.none { it.isAlive }, "All single-entry extraction threads should finish")
        assertTrue(errors.isEmpty(), "Unexpected concurrent single-entry extraction errors: $errors")
        assertEquals(workers, results.size)
        val extractedFiles = Files.walk(tempDir.resolve("extracted")).use { stream ->
            stream.filter { Files.isRegularFile(it) }.toList()
        }
        assertEquals(1, extractedFiles.size, "No sibling or temp files should remain: $extractedFiles")
    }

    @Test
    fun `extractClass - tries exact class name with dollar sign before stripping suffix`() {
        val sourceJar = createTestSourceJar(
            "com/example/Price\$USD.java" to "package com.example; public class Price\$USD {}",
            "com/example/Price.java" to "package com.example; public class Price {}",
        )

        val extracted = assertNotNull(extractor.extractClass(sourceJar, "com.example.Price\$USD"))

        assertTrue(extracted.toString().endsWith("Price\$USD.java"))
        assertTrue(Files.readString(extracted).contains("class Price\$USD"))
    }

    @Test
    fun `extractClass - re-extracts fresh source when archive at same path is replaced`() {
        val jarPath = tempDir.resolve("replaceable-sources.jar")
        createTestSourceJarAt(
            jarPath,
            "com/example/Evolving.java" to "package com.example; class Evolving { int v = 1; }",
        )
        Files.setLastModifiedTime(jarPath, FileTime.from(Instant.ofEpochSecond(1_700_000_000L)))

        val firstPath = assertNotNull(extractor.extractClass(jarPath, "com.example.Evolving"))
        assertTrue(Files.readString(firstPath).contains("v = 1"))

        createTestSourceJarAt(
            jarPath,
            "com/example/Evolving.java" to "package com.example; class Evolving { int v = 2; /* updated */ }",
        )
        Files.setLastModifiedTime(jarPath, FileTime.from(Instant.ofEpochSecond(1_700_000_060L)))

        val restartedExtractor = SourceJarExtractor(tempDir.resolve("extracted"))
        val secondPath = assertNotNull(restartedExtractor.extractClass(jarPath, "com.example.Evolving"))
        assertTrue(Files.readString(secondPath).contains("v = 2"))
    }

    @Test
    fun `extractClass - falls back to groovy candidate when java candidate exceeds maxEntryBytes`() {
        val bounded = SourceJarExtractor(extractionDir = tempDir.resolve("bounded-fallback"), maxEntryBytes = 96)
        val sourceJar = createTestSourceJar(
            "com/example/Dual.java" to "package com.example; class Dual { /* ${"x".repeat(300)} */ }",
            "com/example/Dual.groovy" to "package com.example\nclass Dual {}",
        )

        val extracted = assertNotNull(bounded.extractClass(sourceJar, "com.example.Dual"))

        assertTrue(extracted.toString().endsWith("Dual.groovy"))
        assertEquals("package com.example\nclass Dual {}", Files.readString(extracted))
    }

    // Helper to create test source JARs
    private fun createTestSourceJar(vararg files: Pair<String, String>): Path =
        createTestSourceJarAt(tempDir.resolve("test-sources.jar"), *files)

    private fun createTestSourceJarAt(jarPath: Path, vararg files: Pair<String, String>): Path {
        ZipOutputStream(Files.newOutputStream(jarPath)).use { zip ->
            files.forEach { (path, content) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }

        return jarPath
    }
}
