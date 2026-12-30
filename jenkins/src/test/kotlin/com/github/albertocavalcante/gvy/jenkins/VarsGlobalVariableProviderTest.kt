// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

class VarsGlobalVariableProviderTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `should scan vars directory and detect global variables`() {
        val varsDir = tempDir.resolve("vars")
        Files.createDirectory(varsDir)

        val logScript = varsDir.resolve("log.groovy")
        Files.writeString(logScript, "def info(msg) { println msg }")

        val utilsScript = varsDir.resolve("Utils.groovy")
        Files.writeString(utilsScript, "class Utils {}")

        val provider = VarsGlobalVariableProvider(tempDir)
        val vars = provider.getGlobalVariables()

        assertEquals(2, vars.size)
        assertTrue(vars.any { it.name == "log" })
        assertTrue(vars.any { it.name == "Utils" })
    }

    @Test
    fun `should return variables in deterministic name order`() {
        val varsDir = tempDir.resolve("vars")
        Files.createDirectory(varsDir)

        Files.writeString(varsDir.resolve("b.groovy"), "def call() { }")
        Files.writeString(varsDir.resolve("A.groovy"), "def call() { }")
        Files.writeString(varsDir.resolve("c.groovy"), "def call() { }")

        val provider = VarsGlobalVariableProvider(tempDir)
        val vars = provider.getGlobalVariables()

        assertEquals(listOf("A", "b", "c"), vars.map { it.name })
    }

    @Test
    fun `should resolve exact line for typed call methods`() {
        val varsDir = Files.createDirectory(tempDir.resolve("vars"))

        Files.writeString(
            varsDir.resolve("deploy.groovy"),
            """
            // Deploy helper
            import java.time.Instant

            void call(Map cfg) {
                echo cfg.env
            }
            """.trimIndent(),
        )

        Files.writeString(
            varsDir.resolve("greet.groovy"),
            """
            // Greeting helper

            def helper() { 'hi' }

            String call(String name) {
                return "Hello, ${'$'}name"
            }
            """.trimIndent(),
        )

        val provider = VarsGlobalVariableProvider(tempDir)
        val byName = provider.getGlobalVariables().associateBy { it.name }

        assertEquals(4, byName.getValue("deploy").callLineNumber)
        assertEquals(5, byName.getValue("greet").callLineNumber)
    }

    @Test
    fun `should resolve exact line for annotated call method`() {
        val varsDir = Files.createDirectory(tempDir.resolve("vars"))

        Files.writeString(
            varsDir.resolve("annotated.groovy"),
            """
            // Annotated step

            @SuppressWarnings('Unused') def call() {
                echo 'running'
            }
            """.trimIndent(),
        )

        val provider = VarsGlobalVariableProvider(tempDir)
        val variable = provider.getGlobalVariables().single()

        assertEquals(3, variable.callLineNumber)
    }

    @Test
    fun `should ignore def call inside block comments`() {
        val varsDir = Files.createDirectory(tempDir.resolve("vars"))

        Files.writeString(
            varsDir.resolve("commentOnly.groovy"),
            """
            /*
            def call() {
                echo 'commented out'
            }
            */
            def helper() {}
            """.trimIndent(),
        )

        Files.writeString(
            varsDir.resolve("commentThenReal.groovy"),
            """
            /*
            def call() {
                echo 'commented out'
            }
            */

            void call(Map cfg) {
                echo cfg.name
            }
            """.trimIndent(),
        )

        val provider = VarsGlobalVariableProvider(tempDir)
        val byName = provider.getGlobalVariables().associateBy { it.name }

        assertEquals(1, byName.getValue("commentOnly").callLineNumber)
        assertEquals(7, byName.getValue("commentThenReal").callLineNumber)
    }

    @Test
    fun `should ignore def call inside triple-quoted strings`() {
        val varsDir = Files.createDirectory(tempDir.resolve("vars"))
        val tripleQuote = "\"\"\""

        Files.writeString(
            varsDir.resolve("stringOnly.groovy"),
            """
            def example = $tripleQuote
            def call() {
                echo 'example'
            }
            $tripleQuote
            """.trimIndent(),
        )

        Files.writeString(
            varsDir.resolve("stringThenReal.groovy"),
            """
            def example = $tripleQuote
            def call() {
                echo 'example'
            }
            $tripleQuote

            String call(String name) {
                return name
            }
            """.trimIndent(),
        )

        val provider = VarsGlobalVariableProvider(tempDir)
        val byName = provider.getGlobalVariables().associateBy { it.name }

        assertEquals(1, byName.getValue("stringOnly").callLineNumber)
        assertEquals(7, byName.getValue("stringThenReal").callLineNumber)
    }

    @Test
    fun `should fall back to line 1 when vars script is unparseable`() {
        val varsDir = Files.createDirectory(tempDir.resolve("vars"))

        Files.writeString(
            varsDir.resolve("broken.groovy"),
            """
            // broken syntax
            def call( {
            """.trimIndent(),
        )

        val provider = VarsGlobalVariableProvider(tempDir)
        val variable = provider.getGlobalVariables().single()

        assertEquals(1, variable.callLineNumber)
    }

    @Test
    fun `should cache parsed variables and invalidate when vars directory changes`() {
        val varsDir = Files.createDirectory(tempDir.resolve("vars"))
        val deployFile = varsDir.resolve("deploy.groovy")
        Files.writeString(deployFile, "def call() {}")

        var scanCount = 0
        val provider = VarsGlobalVariableProvider(tempDir) { scanCount++ }

        val first = provider.getGlobalVariables()
        val second = provider.getGlobalVariables()

        assertSame(first, second)
        assertEquals(1, scanCount)
        assertEquals(1, first.single().callLineNumber)

        // Modifying an existing .groovy file invalidates the cache.
        Files.writeString(
            deployFile,
            """
            // updated header

            void call(Map cfg) {
                echo cfg.env
            }
            """.trimIndent(),
        )
        val afterEdit = provider.getGlobalVariables()

        assertNotSame(first, afterEdit)
        assertEquals(2, scanCount)
        assertEquals(3, afterEdit.single().callLineNumber)

        // Adding a companion .txt file invalidates the cache.
        Files.writeString(varsDir.resolve("deploy.txt"), "<p>Deploys the service.</p>")
        val afterDocAdded = provider.getGlobalVariables()

        assertNotSame(afterEdit, afterDocAdded)
        assertEquals(3, scanCount)
        assertTrue(afterDocAdded.single().documentation.contains("Deploys the service."))

        // Adding a new .groovy file invalidates the cache.
        Files.writeString(varsDir.resolve("notify.groovy"), "def call(String msg) {}")
        val afterFileAdded = provider.getGlobalVariables()

        assertNotSame(afterDocAdded, afterFileAdded)
        assertEquals(4, scanCount)
        assertEquals(listOf("deploy", "notify"), afterFileAdded.map { it.name })
    }

    @Test
    fun `should list global variable names without scanning file contents`() {
        val varsDir = Files.createDirectory(tempDir.resolve("vars"))
        Files.writeString(varsDir.resolve("buildApp.groovy"), "def call() {}")
        Files.writeString(varsDir.resolve("buildApp.txt"), "<p>Builds app</p>")
        Files.writeString(varsDir.resolve("deploy.groovy"), "void call(Map cfg) {}")
        Files.createDirectory(varsDir.resolve("nested.groovy"))

        var scanCount = 0
        val provider = VarsGlobalVariableProvider(tempDir) { scanCount++ }

        val first = provider.getGlobalVariableNames()
        val second = provider.getGlobalVariableNames()

        assertEquals(setOf("buildApp", "deploy"), first)
        assertSame(first, second)
        assertEquals(0, scanCount)

        Files.writeString(varsDir.resolve("lint.groovy"), "def call() {}")
        val updated = provider.getGlobalVariableNames()

        assertEquals(setOf("buildApp", "deploy", "lint"), updated)
        assertNotSame(first, updated)
        assertEquals(0, scanCount)

        JenkinsWorkspaceManager(JenkinsConfiguration(), tempDir).use { manager ->
            assertEquals(setOf("buildApp", "deploy", "lint"), manager.getGlobalVariableNames())
        }
    }

    @Test
    fun `should return empty names when vars directory is absent`() {
        val provider = VarsGlobalVariableProvider(tempDir)

        assertEquals(emptySet<String>(), provider.getGlobalVariableNames())
        assertEquals(emptyList<GlobalVariable>(), provider.getGlobalVariables())
    }

    @Test
    fun `should not cache fallback results when a vars file cannot be read`() {
        assumeTrue(Files.getFileAttributeView(tempDir, PosixFileAttributeView::class.java) != null)

        val varsDir = Files.createDirectory(tempDir.resolve("vars"))
        val deployFile = varsDir.resolve("deploy.groovy")
        Files.writeString(
            deployFile,
            """
            // Deploy helper

            void call(Map cfg) {
                echo cfg.env
            }
            """.trimIndent(),
        )
        val docFile = varsDir.resolve("deploy.txt")
        Files.writeString(docFile, "<p>Deploys the service.</p>")

        val readablePerms = PosixFilePermissions.fromString("rw-r--r--")
        var scanCount = 0
        val provider = VarsGlobalVariableProvider(tempDir) { scanCount++ }

        try {
            Files.setPosixFilePermissions(deployFile, emptySet())
            Files.setPosixFilePermissions(docFile, emptySet())
            assumeFalse(Files.isReadable(deployFile) || Files.isReadable(docFile))

            val degraded = provider.getGlobalVariables().single()
            assertEquals(1, degraded.callLineNumber)
            assertEquals("", degraded.documentation)
            assertEquals(1, scanCount)
        } finally {
            Files.setPosixFilePermissions(deployFile, readablePerms)
            Files.setPosixFilePermissions(docFile, readablePerms)
        }

        val recovered = provider.getGlobalVariables()
        assertEquals(2, scanCount)
        assertEquals(3, recovered.single().callLineNumber)
        assertTrue(recovered.single().documentation.contains("Deploys the service."))

        val cached = provider.getGlobalVariables()
        assertSame(recovered, cached)
        assertEquals(2, scanCount)
    }

    @Test
    fun `should ignore symlinked vars entries and symlinked vars directory`() {
        val workspace = Files.createDirectories(tempDir.resolve("workspace"))
        val outside = Files.createDirectories(tempDir.resolve("outside"))
        val outsideGroovy = Files.writeString(outside.resolve("secret.groovy"), "void call() {}")
        val outsideDoc = Files.writeString(outside.resolve("deploy.txt"), "<p>Leaked</p>")

        val varsDir = Files.createDirectory(workspace.resolve("vars"))
        Files.writeString(varsDir.resolve("deploy.groovy"), "void call() {}")
        assumeTrue(tryCreateSymlink(varsDir.resolve("secret.groovy"), outsideGroovy))
        assumeTrue(tryCreateSymlink(varsDir.resolve("deploy.txt"), outsideDoc))

        val provider = VarsGlobalVariableProvider(workspace)
        assertEquals(setOf("deploy"), provider.getGlobalVariableNames())
        val variable = provider.getGlobalVariables().single()
        assertEquals("deploy", variable.name)
        assertEquals("", variable.documentation)

        val linkedWorkspace = Files.createDirectories(tempDir.resolve("linked-workspace"))
        assumeTrue(tryCreateSymlink(linkedWorkspace.resolve("vars"), outside))
        val linkedProvider = VarsGlobalVariableProvider(linkedWorkspace)
        assertEquals(emptySet<String>(), linkedProvider.getGlobalVariableNames())
        assertEquals(emptyList<GlobalVariable>(), linkedProvider.getGlobalVariables())
    }

    @Test
    fun `should bound oversized vars source and documentation files`() {
        val varsDir = Files.createDirectory(tempDir.resolve("vars"))
        val hugeGroovy = varsDir.resolve("huge.groovy")
        Files.writeString(hugeGroovy, "// header\n\nvoid call() {}\n")
        java.io.RandomAccessFile(hugeGroovy.toFile(), "rw").use {
            it.setLength(VarsGlobalVariableProvider.MAX_VARS_SOURCE_BYTES + 1L)
        }
        val hugeDoc = varsDir.resolve("huge.txt")
        Files.writeString(hugeDoc, "<p>Huge doc</p>")
        java.io.RandomAccessFile(hugeDoc.toFile(), "rw").use {
            it.setLength(VarsGlobalVariableProvider.MAX_VARS_DOC_BYTES + 1L)
        }

        val provider = VarsGlobalVariableProvider(tempDir)
        val variable = provider.getGlobalVariables().single()

        assertEquals("huge", variable.name)
        assertEquals(1, variable.callLineNumber)
        assertEquals("", variable.documentation)
    }

    private fun tryCreateSymlink(link: Path, target: Path): Boolean = try {
        Files.createSymbolicLink(link, target)
        true
    } catch (_: Exception) {
        false
    }
}
