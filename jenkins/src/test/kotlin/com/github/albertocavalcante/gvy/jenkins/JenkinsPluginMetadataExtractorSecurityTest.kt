// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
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
}
