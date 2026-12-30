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
    fun `loadGdslFilesWithGlob confines patterns to workspace and rejects traversal and symlinks`() {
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
                "../outside.gdsl",
                outside.toString(),
                "linked.gdsl",
            ),
            workspace,
        )

        assertEquals(2, results.successful.size)
        assertEquals(0, results.failed.size)
        assertEquals(setOf("// Inside", "// Nested"), results.successful.map { it.content }.toSet())
        assertTrue(results.successful.any { it.path.endsWith(insideRelative.fileName.toString()) })
    }

    private fun tryCreateSymlink(link: Path, target: Path): Boolean = try {
        Files.createSymbolicLink(link, target)
        true
    } catch (_: Exception) {
        false
    }
}
