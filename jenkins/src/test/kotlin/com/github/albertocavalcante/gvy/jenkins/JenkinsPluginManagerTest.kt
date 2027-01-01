// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import com.github.albertocavalcante.gvy.build.SourceArtifactResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for JenkinsPluginManager's 4-tier fallback resolution strategy.
 */
class JenkinsPluginManagerTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `registerPluginJar adds jar to cache and resolves steps`(): Unit = runBlocking {
        val mockExtractor = io.mockk.mockk<JenkinsPluginMetadataExtractor>()
        val manager = JenkinsPluginManager(metadataExtractor = mockExtractor)
        val jarPath = tempDir.resolve("test-plugin.jar")
        java.nio.file.Files.createFile(jarPath)

        val stepMetadata = com.github.albertocavalcante.gvy.jenkins.metadata.JenkinsStepMetadata(
            name = "testStep",
            plugin = "test-plugin",
            parameters = emptyMap(),
            documentation = "doc",
        )
        // Mock extraction
        io.mockk.every { mockExtractor.extractFromJar(any(), any()) } returns listOf(stepMetadata)

        // Act: Register the JAR (this method does not exist yet)
        manager.registerPluginJar("test-plugin", jarPath)

        // Assert: Step is resolved
        val resolved = manager.resolveStepMetadata("testStep")
        assertNotNull(resolved, "Should resolve step from registered JAR")
        assertEquals("testStep", resolved.name)
    }

    @Test
    fun `resolveStepMetadata returns bundled step for known step`(): Unit = runBlocking {
        val manager = JenkinsPluginManager()

        val step = manager.resolveStepMetadata("sh")

        assertNotNull(step, "Should resolve 'sh' step from bundled metadata")
        assertEquals("sh", step.name)
    }

    @Test
    fun `resolveStepMetadata returns null for unknown step`(): Unit = runBlocking {
        val manager = JenkinsPluginManager()

        val step = manager.resolveStepMetadata("nonExistentStep12345")

        assertNull(step, "Should return null for unknown step")
    }

    @Test
    fun `resolveStepMetadata resolves echo step`(): Unit = runBlocking {
        val manager = JenkinsPluginManager()

        val step = manager.resolveStepMetadata("echo")

        assertNotNull(step, "Should resolve 'echo' step")
        assertEquals("echo", step.name)
    }

    @Test
    fun `resolveStepMetadata resolves stage step`(): Unit = runBlocking {
        val manager = JenkinsPluginManager()

        val step = manager.resolveStepMetadata("stage")

        assertNotNull(step, "Should resolve 'stage' step")
        assertEquals("stage", step.name)
    }

    @Test
    fun `getAllKnownSteps returns non-empty list`(): Unit = runBlocking {
        val manager = JenkinsPluginManager()

        val steps = manager.getAllKnownSteps()

        assertTrue(steps.isNotEmpty(), "Should have known steps")
        assertTrue(steps.size > 10, "Should have more than 10 known steps")
    }

    @Test
    fun `getAllKnownSteps includes common pipeline steps`(): Unit = runBlocking {
        val manager = JenkinsPluginManager()

        val steps = manager.getAllKnownSteps()

        assertTrue("sh" in steps, "Should include 'sh' step")
        assertTrue("echo" in steps, "Should include 'echo' step")
        assertTrue("stage" in steps, "Should include 'stage' step")
    }

    @Test
    fun `resolveStepMetadata resolves node step`(): Unit = runBlocking {
        val manager = JenkinsPluginManager()

        val step = manager.resolveStepMetadata("node")

        assertNotNull(step, "Should resolve 'node' step")
        assertEquals("node", step.name)
    }

    @Test
    fun `resolveStepMetadata is case-sensitive`(): Unit = runBlocking {
        val manager = JenkinsPluginManager()

        val upperCase = manager.resolveStepMetadata("SH")
        val lowerCase = manager.resolveStepMetadata("sh")

        assertNull(upperCase, "Step names should be case-sensitive")
        assertNotNull(lowerCase, "Lowercase 'sh' should be found")
    }

    @Test
    fun `resolveStepMetadata empty string returns null`(): Unit = runBlocking {
        val manager = JenkinsPluginManager()

        val step = manager.resolveStepMetadata("")

        assertNull(step, "Empty string should return null")
    }

    @Test
    fun `multiple calls return consistent results`(): Unit = runBlocking {
        val manager = JenkinsPluginManager()

        val first = manager.resolveStepMetadata("git")
        val second = manager.resolveStepMetadata("git")

        assertEquals(first, second, "Multiple calls should return same result")
    }

    @Test
    fun `resolveStepMetadata rethrows CancellationException from plugin resolution`(): Unit = runBlocking {
        val pluginsFile = tempDir.resolve("plugins.txt")
        Files.writeString(pluginsFile, "org.jenkins-ci.plugins.workflow:workflow-basic-steps:1.0\n")
        val cancellingResolver = object : SourceArtifactResolver {
            override val cacheDir: Path = tempDir

            override suspend fun resolveSourceJar(groupId: String, artifactId: String, version: String): Path? =
                throw CancellationException("caller cancelled")

            override fun isSourcesCached(groupId: String, artifactId: String, version: String): Boolean = false
        }
        val manager = JenkinsPluginManager(sourceResolver = cancellingResolver)

        assertFailsWith<CancellationException> {
            manager.resolveStepMetadata(stepName = "unknownCustomStep", workspaceRoot = tempDir)
        }
    }

    @Test
    fun `registerPluginJar reads registered jar without requiring heuristic plugin filename`(): Unit = runBlocking {
        val mockExtractor = io.mockk.mockk<JenkinsPluginMetadataExtractor>()
        val manager = JenkinsPluginManager(metadataExtractor = mockExtractor)
        val jarPath = tempDir.resolve("lockable-resources.jar")
        Files.createFile(jarPath)

        val stepMetadata = com.github.albertocavalcante.gvy.jenkins.metadata.JenkinsStepMetadata(
            name = "lock",
            plugin = "lockable-resources",
            parameters = emptyMap(),
            documentation = "Lock a shared resource",
        )
        io.mockk.every { mockExtractor.extractFromJar(jarPath, "lockable-resources") } returns listOf(stepMetadata)

        manager.registerPluginJar("lockable-resources", jarPath)

        val resolved = manager.resolveStepMetadata("lock")
        assertNotNull(resolved, "Registered JAR 'lockable-resources.jar' should not be skipped by filename heuristic")
        assertEquals("lock", resolved.name)
        assertEquals("lockable-resources", resolved.plugin)
    }

    @Test
    fun `classpath scan still skips non-plugin library jars by filename heuristic`(): Unit = runBlocking {
        val mockExtractor = io.mockk.mockk<JenkinsPluginMetadataExtractor>()
        val manager = JenkinsPluginManager(metadataExtractor = mockExtractor)
        val libraryJar = tempDir.resolve("guava-32.0.jar")
        Files.createFile(libraryJar)

        val resolved = manager.resolveStepMetadata("nonExistentStepFromGuava", classpathJars = listOf(libraryJar))

        assertNull(resolved)
        io.mockk.verify(exactly = 0) { mockExtractor.extractFromJar(libraryJar, any()) }
    }
}
