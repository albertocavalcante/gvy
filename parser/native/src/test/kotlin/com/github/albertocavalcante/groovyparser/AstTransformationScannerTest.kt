// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AstTransformationScannerTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `reuses cached jar scan across repeated parses until the jar changes`() {
        val opened = mutableListOf<Path>()
        val scanner = AstTransformationScanner(onJarOpened = opened::add)
        val jar = writeTransformJar(
            "transforms.jar",
            "# comment\ncom.example.FirstTransform\n",
            mtimeMillis = 1_700_000_000_000L,
        )

        assertEquals(setOf("com.example.FirstTransform"), scanner.scan(listOf(jar)))
        assertEquals(setOf("com.example.FirstTransform"), scanner.scan(listOf(jar)))
        assertEquals(1, opened.size, "Unchanged JAR should only be opened once")

        writeTransformJar(
            "transforms.jar",
            "com.example.FirstTransform\ncom.example.SecondTransform\n",
            mtimeMillis = 1_700_000_005_000L,
        )

        assertEquals(
            setOf("com.example.FirstTransform", "com.example.SecondTransform"),
            scanner.scan(listOf(jar)),
        )
        assertEquals(2, opened.size, "Modified JAR should invalidate the cached scan")
    }

    @Test
    fun `caches jars without AST transformation service entries`() {
        val opened = mutableListOf<Path>()
        val scanner = AstTransformationScanner(onJarOpened = opened::add)
        val plainJar = directory.resolve("plain.jar")
        JarOutputStream(Files.newOutputStream(plainJar)).use { jar ->
            jar.putNextEntry(JarEntry("com/example/Dummy.txt"))
            jar.write("hello".toByteArray())
            jar.closeEntry()
        }

        assertTrue(scanner.scan(listOf(plainJar)).isEmpty())
        assertTrue(scanner.scan(listOf(plainJar)).isEmpty())
        assertEquals(1, opened.size, "JAR without service file should be cached as empty")
    }

    @Test
    fun `scans and invalidates directory service files on modification`() {
        val scanner = AstTransformationScanner()
        val classesDir = directory.resolve("classes")
        val serviceFile = classesDir.resolve(AST_TRANSFORMATION_SERVICE_FILE)
        Files.createDirectories(serviceFile.parent)
        Files.writeString(serviceFile, "com.example.DirTransformA\n")
        Files.setLastModifiedTime(serviceFile, FileTime.fromMillis(1_700_000_000_000L))

        assertEquals(setOf("com.example.DirTransformA"), scanner.scan(listOf(classesDir)))

        Files.writeString(serviceFile, "com.example.DirTransformB\n")
        Files.setLastModifiedTime(serviceFile, FileTime.fromMillis(1_700_000_005_000L))

        assertEquals(setOf("com.example.DirTransformB"), scanner.scan(listOf(classesDir)))
    }

    @Test
    fun `replacing a jar with the same size and timestamp refreshes the scan once`() {
        val opened = mutableListOf<Path>()
        val scanner = AstTransformationScanner(onJarOpened = opened::add)
        val jar = writeTransformJar("transforms.jar", "example.A\n", 1_700_000_000_000L)
        val replacement = writeTransformJar("replacement.jar", "example.B\n", 1_700_000_000_000L)
        assertEquals(Files.size(jar), Files.size(replacement))
        assertEquals(setOf("example.A"), scanner.scan(listOf(jar)))

        Files.move(replacement, jar, StandardCopyOption.REPLACE_EXISTING)

        assertEquals(setOf("example.B"), scanner.scan(listOf(jar)))
        assertEquals(setOf("example.B"), scanner.scan(listOf(jar)))
        assertEquals(listOf(jar, jar), opened)
    }

    @Test
    fun `replacing a directory service descriptor with the same size and timestamp refreshes the scan`() {
        val scanner = AstTransformationScanner()
        val service = directory.resolve(AST_TRANSFORMATION_SERVICE_FILE)
        Files.createDirectories(service.parent)
        Files.writeString(service, "example.A\n")
        val replacement = Files.writeString(directory.resolve("replacement"), "example.B\n")
        Files.setLastModifiedTime(replacement, Files.getLastModifiedTime(service))
        assertEquals(setOf("example.A"), scanner.scan(listOf(directory)))

        Files.move(replacement, service, StandardCopyOption.REPLACE_EXISTING)

        assertEquals(setOf("example.B"), scanner.scan(listOf(directory)))
    }

    @Test
    fun `facade skips AST transformation scanning at CONVERSION phase`() {
        val opened = mutableListOf<Path>()
        val scans = mutableListOf<List<Path>>()
        val scanner = AstTransformationScanner(onJarOpened = opened::add, onScan = scans::add)
        val facade = GroovyParserFacade(
            ClassLoader.getPlatformClassLoader(),
            ::SdkFallbackGroovyClassLoader,
            observeCompilation = null,
            transformationScanner = scanner,
        )
        val jar = writeTransformJar("transforms.jar", "com.example.FirstTransform\n", 1_700_000_000_000L)

        val result = facade.parse(
            ParseRequest(
                uri = URI.create("file:///Example.groovy"),
                content = "class Example {}",
                classpath = listOf(jar),
                compilePhase = Phases.CONVERSION,
            ),
        )
        result.compilationUnit.classLoader.use {
            assertTrue(scans.isEmpty(), "CONVERSION parse must skip AST transformation scan: $scans")
            assertTrue(opened.isEmpty(), "CONVERSION parse must not open classpath jars: $opened")
        }
    }

    @Test
    fun `facade hoists AST transformation scanning across stub retries`() {
        val opened = mutableListOf<Path>()
        val scans = mutableListOf<List<Path>>()
        val scanner = AstTransformationScanner(onJarOpened = opened::add, onScan = scans::add)
        val facade = GroovyParserFacade(
            ClassLoader.getPlatformClassLoader(),
            ::SdkFallbackGroovyClassLoader,
            observeCompilation = null,
            transformationScanner = scanner,
        )
        val jar = writeTransformJar("transforms.jar", "com.example.FirstTransform\n", 1_700_000_000_000L)

        val result = facade.parse(
            ParseRequest(
                uri = URI.create("file:///Example.groovy"),
                content = "class Example { Missing field }",
                classpath = listOf(jar),
                compilePhase = Phases.CANONICALIZATION,
            ),
        )
        result.compilationUnit.classLoader.use {
            assertTrue(result.outcome.stubbedClasses.isNotEmpty())
            assertTrue(assertNotNull(result.compilationWork).stubRetries > 0)
            assertEquals(1, scans.size, "Retries must reuse one AST transformation scan per parse")
            assertEquals(listOf(jar), opened)
            assertTrue(
                "com.example.FirstTransform" in result.compilationUnit.configuration.disabledGlobalASTTransformations,
            )
        }
    }

    private fun writeTransformJar(name: String, content: String, mtimeMillis: Long): Path {
        val jarPath = directory.resolve(name)
        JarOutputStream(Files.newOutputStream(jarPath)).use { jar ->
            jar.putNextEntry(JarEntry(AST_TRANSFORMATION_SERVICE_FILE))
            jar.write(content.toByteArray())
            jar.closeEntry()
        }
        Files.setLastModifiedTime(jarPath, FileTime.fromMillis(mtimeMillis))
        return jarPath
    }
}
