// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gdsl

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for GDSL file loading and parsing.
 */
class GdslLoaderTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `should load GDSL file from path`() {
        val gdslContent = """
            contributor(context()) {
                method name: 'node', type: void, params: [body: Closure]
                method name: 'stage', type: void, params: [name: String, body: Closure]
            }
        """.trimIndent()

        val gdslFile = tempDir.resolve("pipeline.gdsl")
        Files.writeString(gdslFile, gdslContent)

        val loader = GdslLoader()
        val result = loader.loadGdslFile(gdslFile.toString())

        assertNotNull(result)
        assertTrue(result.isSuccess)
        assertEquals(gdslContent, result.content)
    }

    @Test
    fun `should handle missing GDSL file gracefully`() {
        val loader = GdslLoader()
        val result = loader.loadGdslFile("/nonexistent/file.gdsl")

        assertNotNull(result)
        assertTrue(result.isFailure)
        assertNotNull(result.error)
    }

    @Test
    fun `should load multiple GDSL files`() {
        val gdsl1 = tempDir.resolve("pipeline.gdsl")
        Files.writeString(gdsl1, "// Pipeline GDSL")

        val gdsl2 = tempDir.resolve("steps.gdsl")
        Files.writeString(gdsl2, "// Steps GDSL")

        val loader = GdslLoader()
        val results = loader.loadAllGdslFiles(
            listOf(
                gdsl1.toString(),
                gdsl2.toString(),
            ),
        )

        assertEquals(2, results.successful.size)
        assertEquals(0, results.failed.size)
    }

    @Test
    fun `should report failures for missing files in batch load`() {
        val gdsl1 = tempDir.resolve("existing.gdsl")
        Files.writeString(gdsl1, "// Existing")

        val loader = GdslLoader()
        val results = loader.loadAllGdslFiles(
            listOf(
                gdsl1.toString(),
                "/nonexistent/missing.gdsl",
            ),
        )

        assertEquals(1, results.successful.size)
        assertEquals(1, results.failed.size)
    }

    @Test
    fun `should handle empty GDSL paths list`() {
        val loader = GdslLoader()
        val results = loader.loadAllGdslFiles(emptyList())

        assertEquals(0, results.successful.size)
        assertEquals(0, results.failed.size)
    }

    @Test
    fun `a file larger than the GDSL size limit is rejected without reading it`() {
        val gdslFile = tempDir.resolve("huge.gdsl")
        java.io.RandomAccessFile(gdslFile.toFile(), "rw").use { it.setLength(GdslExecutor.MAX_SOURCE_SIZE + 1L) }

        val result = GdslLoader().loadGdslFile(gdslFile.toString())

        assertTrue(result.isFailure)
        assertNull(result.content)
        assertTrue(result.error!!.contains("larger than"), result.error)
    }

    @Test
    fun `symlinked GDSL file is rejected by loadGdslFile`() {
        val target = Files.writeString(tempDir.resolve("real.gdsl"), "// Real")
        val link = tempDir.resolve("link.gdsl")
        org.junit.jupiter.api.Assumptions.assumeTrue(tryCreateSymlink(link, target))

        val result = GdslLoader().loadGdslFile(link.toString())

        assertTrue(result.isFailure)
        assertNull(result.content)
        assertTrue(result.error!!.contains("Not a regular file"), result.error)
    }

    @Test
    fun `loadGdslFilesWithGlob confines relative patterns to workspace and allows explicit absolute paths`() {
        val workspace = Files.createDirectories(tempDir.resolve("workspace"))
        val outside = Files.writeString(tempDir.resolve("outside.gdsl"), "// Outside")
        val insideRelative = Files.writeString(workspace.resolve("inside.gdsl"), "// Inside")
        val insideSub = Files.createDirectories(workspace.resolve("sub")).resolve("nested.gdsl")
        Files.writeString(insideSub, "// Nested")
        val symlink = workspace.resolve("linked.gdsl")
        org.junit.jupiter.api.Assumptions.assumeTrue(tryCreateSymlink(symlink, outside))

        val results = GdslLoader().loadGdslFilesWithGlob(
            listOf(
                "inside.gdsl",
                insideSub.toString(),
                outside.toString(),
                "../outside.gdsl",
                "../*.gdsl",
                "linked.gdsl",
            ),
            workspace,
        )

        assertEquals(3, results.successful.size)
        assertEquals(3, results.failed.size)
        assertEquals(setOf("// Inside", "// Nested", "// Outside"), results.successful.map { it.content }.toSet())
        assertTrue(results.successful.any { it.path.endsWith(insideRelative.fileName.toString()) })
        assertEquals(setOf("../outside.gdsl", "../*.gdsl", "linked.gdsl"), results.failed.map { it.path }.toSet())
    }

    @Test
    fun `loadGdslFilesWithGlob expands relative single file and glob patterns`() {
        val workspace = Files.createDirectories(tempDir.resolve("workspace"))
        Files.writeString(workspace.resolve("root.gdsl"), "// Root")
        val dslDir = Files.createDirectories(workspace.resolve("dsl"))
        Files.writeString(dslDir.resolve("a.gdsl"), "// A")
        Files.writeString(dslDir.resolve("b.gdsl"), "// B")
        val deepDir = Files.createDirectories(dslDir.resolve("deep"))
        Files.writeString(deepDir.resolve("c.gdsl"), "// C")
        Files.writeString(dslDir.resolve("ignore.txt"), "// Ignore")

        val loader = GdslLoader()

        val single = loader.loadGdslFilesWithGlob(listOf("dsl/a.gdsl"), workspace)
        assertEquals(listOf("// A"), single.successful.map { it.content })
        assertTrue(single.failed.isEmpty())

        val shallowGlob = loader.loadGdslFilesWithGlob(listOf("dsl/*.gdsl"), workspace)
        assertEquals(listOf("// A", "// B"), shallowGlob.successful.map { it.content })
        assertTrue(shallowGlob.failed.isEmpty())

        val recursiveGlob = loader.loadGdslFilesWithGlob(listOf("**/*.gdsl"), workspace)
        assertEquals(setOf("// Root", "// A", "// B", "// C"), recursiveGlob.successful.map { it.content }.toSet())
        assertTrue(recursiveGlob.failed.isEmpty())
    }

    @Test
    fun `loadGdslFilesWithGlob preserves unmatched pattern as failure warning`() {
        val workspace = Files.createDirectories(tempDir.resolve("workspace"))

        val results = GdslLoader().loadGdslFilesWithGlob(
            listOf("dsl/*.gdsl", "dsl/missing.gdsl", "/nonexistent/pipeline.gdsl"),
            workspace,
        )

        assertTrue(results.successful.isEmpty())
        assertEquals(3, results.failed.size)
        assertTrue(results.failed.any { it.path == "dsl/*.gdsl" })
        assertTrue(results.failed.any { it.path.endsWith("dsl/missing.gdsl") })
        assertTrue(results.failed.any { it.path == "/nonexistent/pipeline.gdsl" })
    }

    @Test
    fun `loadGdslFilesWithGlob normalizes backslash separators in relative globs`() {
        val workspace = Files.createDirectories(tempDir.resolve("workspace"))
        Files.writeString(workspace.resolve("root.gdsl"), "// Root")
        val dslDir = Files.createDirectories(workspace.resolve("dsl"))
        Files.writeString(dslDir.resolve("a.gdsl"), "// A")
        Files.writeString(dslDir.resolve("b.gdsl"), "// B")
        val deepDir = Files.createDirectories(dslDir.resolve("deep"))
        Files.writeString(deepDir.resolve("c.gdsl"), "// C")

        val loader = GdslLoader()

        val shallow = loader.loadGdslFilesWithGlob(listOf("dsl\\*.gdsl"), workspace)
        assertEquals(listOf("// A", "// B"), shallow.successful.map { it.content })
        assertTrue(shallow.failed.isEmpty())

        val currentFolderPrefixed = loader.loadGdslFilesWithGlob(listOf(".\\dsl\\*.gdsl"), workspace)
        assertEquals(listOf("// A", "// B"), currentFolderPrefixed.successful.map { it.content })
        assertTrue(currentFolderPrefixed.failed.isEmpty())

        val recursive = loader.loadGdslFilesWithGlob(listOf("**\\*.gdsl"), workspace)
        assertEquals(setOf("// Root", "// A", "// B", "// C"), recursive.successful.map { it.content }.toSet())
        assertTrue(recursive.failed.isEmpty())
    }

    @Test
    fun `splitAbsoluteGlob keeps root slash for bare Windows drive prefixes`() {
        assertEquals("C:/" to "*.gdsl", GdslLoader.splitAbsoluteGlob("C:\\*.gdsl"))
        assertEquals("C:/" to "**/*.gdsl", GdslLoader.splitAbsoluteGlob("C:\\**\\*.gdsl"))
        assertEquals("C:/dsl" to "*.gdsl", GdslLoader.splitAbsoluteGlob("C:\\dsl\\*.gdsl"))
        assertEquals("/" to "*.gdsl", GdslLoader.splitAbsoluteGlob("/*.gdsl"))
    }

    @Test
    fun `loadGdslFilesWithGlob deduplicates canonical files across overlapping patterns`() {
        val workspace = Files.createDirectories(tempDir.resolve("workspace"))
        val dslDir = Files.createDirectories(workspace.resolve("dsl"))
        val aFile = Files.writeString(dslDir.resolve("a.gdsl"), "// A")
        Files.writeString(dslDir.resolve("b.gdsl"), "// B")

        val results = GdslLoader().loadGdslFilesWithGlob(
            listOf("dsl/a.gdsl", "dsl/*.gdsl", aFile.toString()),
            workspace,
        )

        assertEquals(listOf("// A", "// B"), results.successful.map { it.content })
        assertTrue(results.failed.isEmpty())
    }

    @Test
    fun `loadGdslFilesWithGlob loads literal regular files containing glob characters while preserving confinement`() {
        val workspace = Files.createDirectories(tempDir.resolve("workspace"))
        val dslDir = Files.createDirectories(workspace.resolve("dsl"))
        val relativeLiteral = Files.writeString(dslDir.resolve("pipeline[1].gdsl"), "// Relative Literal")
        Files.writeString(dslDir.resolve("other.gdsl"), "// Other")
        val outsideLiteral = Files.writeString(tempDir.resolve("outside[1].gdsl"), "// Outside Literal")
        val symlinkLiteral = workspace.resolve("linked[1].gdsl")
        org.junit.jupiter.api.Assumptions.assumeTrue(tryCreateSymlink(symlinkLiteral, outsideLiteral))

        val results = GdslLoader().loadGdslFilesWithGlob(
            listOf(
                "dsl/pipeline[1].gdsl",
                "dsl/*.gdsl",
                relativeLiteral.toString(),
                outsideLiteral.toString(),
                "../outside[1].gdsl",
                "linked[1].gdsl",
            ),
            workspace,
        )

        assertEquals(
            listOf("// Relative Literal", "// Other", "// Outside Literal"),
            results.successful.map { it.content },
        )
        assertEquals(setOf("../outside[1].gdsl", "linked[1].gdsl"), results.failed.map { it.path }.toSet())
    }

    @Test
    fun `loadGdslFilesWithGlob reports truncated glob walk as a failure warning`() {
        val workspace = Files.createDirectories(tempDir.resolve("workspace"))
        val dslDir = Files.createDirectories(workspace.resolve("dsl"))
        for (i in 1..6) {
            Files.writeString(dslDir.resolve("file$i.gdsl"), "// File $i")
        }

        val results = GdslLoader(maxWalkEntries = 3).loadGdslFilesWithGlob(listOf("**/*.gdsl"), workspace)

        assertEquals(1, results.failed.size)
        val failure = results.failed.single()
        assertEquals("**/*.gdsl", failure.path)
        assertTrue(failure.error!!.contains("truncated"), failure.error)
    }

    private fun tryCreateSymlink(link: Path, target: Path): Boolean = try {
        Files.createSymbolicLink(link, target)
        true
    } catch (_: Exception) {
        false
    }
}
