// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JenkinsPluginMetadataExtractorSecurityTest {

    @Test
    fun `skips oversized GlobalVariable service entry in plugin JAR`(@TempDir tempDir: Path) {
        val jarPath = tempDir.resolve("oversized-service.jar")
        val oversizedContent = ("com.example.FakeGlobal\n").repeat(60_000).toByteArray(Charsets.UTF_8)
        JarOutputStream(Files.newOutputStream(jarPath)).use { jar ->
            jar.putNextEntry(JarEntry(JenkinsPluginMetadataExtractor.GLOBAL_VARIABLE_SERVICE))
            jar.write(oversizedContent)
            jar.closeEntry()
        }

        val variables = JenkinsPluginMetadataExtractor().extractGlobalVariables(jarPath, "test-plugin")

        assertTrue(variables.isEmpty())
    }

    @Test
    fun `rejects oversized plugin JAR before scanning`(@TempDir tempDir: Path) {
        val jarPath = createServiceJar(tempDir.resolve("large.jar"), extraEntries = 0)
        val tinySizeLimit = Files.size(jarPath) - 1L
        val extractor = JenkinsPluginMetadataExtractor(
            maxArchiveBytes = tinySizeLimit,
            maxArchiveEntries = JenkinsPluginMetadataExtractor.DEFAULT_MAX_ARCHIVE_ENTRIES,
        )

        assertTrue(extractor.extractFromJar(jarPath, "test-plugin").isEmpty())
        assertTrue(extractor.extractGlobalVariables(jarPath, "test-plugin").isEmpty())
    }

    @Test
    fun `rejects plugin JAR exceeding entry count limit before scanning`(@TempDir tempDir: Path) {
        val jarPath = createServiceJar(tempDir.resolve("many-entries.jar"), extraEntries = 5)
        val strictExtractor = JenkinsPluginMetadataExtractor(
            maxArchiveBytes = JenkinsPluginMetadataExtractor.DEFAULT_MAX_ARCHIVE_BYTES,
            maxArchiveEntries = 3,
        )
        val lenientExtractor = JenkinsPluginMetadataExtractor(
            maxArchiveBytes = JenkinsPluginMetadataExtractor.DEFAULT_MAX_ARCHIVE_BYTES,
            maxArchiveEntries = 20,
        )

        assertTrue(strictExtractor.extractFromJar(jarPath, "test-plugin").isEmpty())
        assertTrue(strictExtractor.extractGlobalVariables(jarPath, "test-plugin").isEmpty())
        assertEquals(1, lenientExtractor.extractGlobalVariables(jarPath, "test-plugin").size)
    }

    @Test
    fun `rejects symlinked plugin JAR path`(@TempDir tempDir: Path) {
        val realJar = createServiceJar(tempDir.resolve("real.jar"), extraEntries = 0)
        val symlinkJar = tempDir.resolve("linked.jar")
        val created = try {
            Files.createSymbolicLink(symlinkJar, realJar)
            true
        } catch (_: Exception) {
            false
        }
        assumeTrue(created)

        val extractor = JenkinsPluginMetadataExtractor()
        assertTrue(extractor.extractFromJar(symlinkJar, "test-plugin").isEmpty())
        assertTrue(extractor.extractGlobalVariables(symlinkJar, "test-plugin").isEmpty())
    }

    private fun createServiceJar(jarPath: Path, extraEntries: Int): Path {
        JarOutputStream(Files.newOutputStream(jarPath)).use { jar ->
            jar.putNextEntry(JarEntry(JenkinsPluginMetadataExtractor.GLOBAL_VARIABLE_SERVICE))
            jar.write("com.example.DemoGlobalVariable\n".toByteArray(Charsets.UTF_8))
            jar.closeEntry()
            repeat(extraEntries) { index ->
                jar.putNextEntry(JarEntry("dummy/entry-$index.txt"))
                jar.write("x".toByteArray(Charsets.UTF_8))
                jar.closeEntry()
            }
        }
        return jarPath
    }
}
