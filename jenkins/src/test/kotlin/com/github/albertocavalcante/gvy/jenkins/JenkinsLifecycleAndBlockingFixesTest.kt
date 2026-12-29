// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class JenkinsLifecycleAndBlockingFixesTest {

    @Test
    fun `LibrarySourceLoader is lazy and closeable without creating temp dir on unused instance`() {
        LibrarySourceLoader().use { loader ->
            assertTrue(loader.getExtractedSourceRoots().isEmpty())
        }
    }

    @Test
    fun `JenkinsPluginManager getRegisteredPluginJars is synchronous`(@TempDir tempDir: Path) {
        val manager = JenkinsPluginManager()
        val jar = tempDir.resolve("workflow-cps.jar")
        runBlocking {
            manager.registerPluginJar("workflow-cps", jar)
        }
        assertEquals(listOf(jar), manager.getRegisteredPluginJars())
    }

    @Test
    fun `JenkinsWorkspaceManager implements Closeable`(@TempDir tempDir: Path) {
        JenkinsWorkspaceManager(JenkinsConfiguration(), tempDir).use { manager ->
            assertTrue(manager.getLibrarySourceRoots().isEmpty())
        }
    }
}
