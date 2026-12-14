// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibrarySourceLoaderTest {

    @TempDir
    lateinit var tempDir: Path

    private fun sourcesJar(): Path {
        val jar = tempDir.resolve("lib-sources.jar")
        JarOutputStream(Files.newOutputStream(jar)).use { out ->
            out.putNextEntry(JarEntry("vars/hello.groovy"))
            out.write("def call() {}".toByteArray())
            out.closeEntry()
        }
        return jar
    }

    private fun library(name: String) =
        SharedLibrary(name = name, jar = "unused.jar", sourcesJar = sourcesJar().toString())

    @Test
    fun `a normal library name extracts inside the extraction directory`() {
        LibrarySourceLoader().use { loader ->
            val extracted = assertNotNull(loader.extractSources(library("my-lib")))

            assertTrue(Files.isRegularFile(extracted.resolve("vars/hello.groovy")))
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
