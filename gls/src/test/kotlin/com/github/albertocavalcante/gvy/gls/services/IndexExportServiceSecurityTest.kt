// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.groovylsp.indexing.IndexFormat
import com.github.albertocavalcante.gvy.gls.providers.indexing.ExportIndexParams
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IndexExportServiceSecurityTest {

    @Test
    fun `confined export rejects paths outside workspace root`(@TempDir tempDir: Path) {
        val workspace = Files.createDirectory(tempDir.resolve("workspace"))
        val outside = tempDir.resolve("outside.scip")
        Files.writeString(outside, "sentinel")
        val service = IndexExportService { null }

        assertFailsWith<IllegalArgumentException> {
            service.exportIndex(
                ExportIndexParams(IndexFormat.SCIP, "../outside.scip"),
                workspace,
                confineOutputToWorkspace = true,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            service.exportIndex(
                ExportIndexParams(IndexFormat.SCIP, outside.toAbsolutePath().toString()),
                workspace,
                confineOutputToWorkspace = true,
            )
        }
        assertEquals("sentinel", Files.readString(outside))
    }

    @Test
    fun `confined export rejects symlink escape`(@TempDir tempDir: Path) {
        val workspace = Files.createDirectory(tempDir.resolve("workspace"))
        val outsideDir = Files.createDirectory(tempDir.resolve("outside"))
        val outsideFile = outsideDir.resolve("victim.scip")
        Files.writeString(outsideFile, "untouched")
        val linkDir = workspace.resolve("escape")
        try {
            Files.createSymbolicLink(linkDir, outsideDir)
        } catch (e: UnsupportedOperationException) {
            assumeTrue(false, "symlinks unsupported: $e")
        } catch (e: IOException) {
            assumeTrue(false, "symlinks unsupported: $e")
        }

        val service = IndexExportService { null }
        assertFailsWith<IllegalArgumentException> {
            service.exportIndex(
                ExportIndexParams(IndexFormat.SCIP, "escape/victim.scip"),
                workspace,
                confineOutputToWorkspace = true,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            service.exportIndex(
                ExportIndexParams(IndexFormat.SCIP, linkDir.resolve("victim.scip").toString()),
                workspace,
                confineOutputToWorkspace = true,
            )
        }
        assertEquals("untouched", Files.readString(outsideFile))
    }

    @Test
    fun `confined export accepts absolute output path through symlinked workspace root`(@TempDir tempDir: Path) {
        val realWorkspace = Files.createDirectory(tempDir.resolve("real-workspace"))
        Files.writeString(realWorkspace.resolve("App.groovy"), "class App {}")
        val workspaceLink = tempDir.resolve("workspace-link")
        try {
            Files.createSymbolicLink(workspaceLink, realWorkspace)
        } catch (e: UnsupportedOperationException) {
            assumeTrue(false, "symlinks unsupported: $e")
        } catch (e: IOException) {
            assumeTrue(false, "symlinks unsupported: $e")
        }

        val service = IndexExportService { null }
        val absoluteViaLink = workspaceLink.resolve(".gvy/index.scip").toAbsolutePath().toString()
        val message = service.exportIndex(
            ExportIndexParams(IndexFormat.SCIP, absoluteViaLink),
            workspaceLink,
            confineOutputToWorkspace = true,
        )

        val outputFile = realWorkspace.resolve(".gvy/index.scip")
        assertTrue(message.startsWith("Successfully exported SCIP index"))
        assertTrue(Files.exists(outputFile))
        assertTrue(
            Files.readAllBytes(outputFile).decodeToString().contains("App.groovy"),
            "Exported SCIP index should include App.groovy when traversing a symlinked workspace root",
        )
    }

    @Test
    fun `unconfined CLI export updates existing symlink target instead of replacing symlink`(@TempDir tempDir: Path) {
        val workspace = Files.createDirectory(tempDir.resolve("workspace"))
        Files.writeString(workspace.resolve("App.groovy"), "class App {}")
        val target = tempDir.resolve("real-index.scip")
        Files.writeString(target, "old")
        val link = tempDir.resolve("link.scip")
        try {
            Files.createSymbolicLink(link, target)
        } catch (e: UnsupportedOperationException) {
            assumeTrue(false, "symlinks unsupported: $e")
        } catch (e: IOException) {
            assumeTrue(false, "symlinks unsupported: $e")
        }

        IndexExportService { null }.exportIndex(
            ExportIndexParams(IndexFormat.SCIP, link.toAbsolutePath().toString()),
            workspace,
            confineOutputToWorkspace = false,
        )

        assertTrue(Files.isSymbolicLink(link))
        assertTrue(Files.readAllBytes(target).decodeToString().contains("App.groovy"))
    }

    @Test
    fun `confined export writes valid workspace relative output`(@TempDir tempDir: Path) {
        val workspace = Files.createDirectory(tempDir.resolve("workspace"))
        Files.writeString(workspace.resolve("App.groovy"), "class App {}")
        val service = IndexExportService { null }

        val message = service.exportIndex(
            ExportIndexParams(IndexFormat.SCIP, ".gvy/index.scip"),
            workspace,
            confineOutputToWorkspace = true,
        )

        assertTrue(message.startsWith("Successfully exported SCIP index"))
        assertTrue(Files.exists(workspace.resolve(".gvy/index.scip")))
    }
}
