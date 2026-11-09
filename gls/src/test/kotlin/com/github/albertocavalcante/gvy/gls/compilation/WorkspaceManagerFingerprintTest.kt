package com.github.albertocavalcante.gvy.gls.compilation

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Verifies that [WorkspaceManager.getConfigurationFingerprint] is computed once per distinct
 * configuration and invalidated by every mutation of its inputs.
 */
class WorkspaceManagerFingerprintTest {

    @TempDir
    lateinit var tempDir: Path

    private val computeCount = AtomicInteger()

    private fun newManager() = WorkspaceManager { deps, roots ->
        computeCount.incrementAndGet()
        ConfigurationFingerprint.compute(deps, roots)
    }

    @Test
    fun `unchanged inputs compute the fingerprint once`() {
        val manager = newManager()
        manager.updateDependencies(listOf(Path.of("/lib/a.jar")))

        val first = manager.getConfigurationFingerprint()
        val second = manager.getConfigurationFingerprint()

        assertEquals(first, second)
        assertEquals(1, computeCount.get())
    }

    @Test
    fun `updating the classpath yields a new fingerprint`() {
        val manager = newManager()
        manager.updateDependencies(listOf(Path.of("/lib/a.jar")))
        val before = manager.getConfigurationFingerprint()

        manager.updateDependencies(listOf(Path.of("/lib/a.jar"), Path.of("/lib/b.jar")))
        val after = manager.getConfigurationFingerprint()

        assertNotEquals(before, after)
        assertEquals(2, computeCount.get())
    }

    @Test
    fun `a no-op classpath update keeps the cached fingerprint`() {
        val manager = newManager()
        manager.updateDependencies(listOf(Path.of("/lib/a.jar")))
        manager.getConfigurationFingerprint()

        manager.updateDependencies(listOf(Path.of("/lib/a.jar")))
        manager.getConfigurationFingerprint()

        assertEquals(1, computeCount.get())
    }

    @Test
    fun `updating the workspace model invalidates the fingerprint`() {
        val manager = newManager()
        val srcA = tempDir.resolve("a").also { it.toFile().mkdirs() }
        val srcB = tempDir.resolve("b").also { it.toFile().mkdirs() }

        manager.updateWorkspaceModel(tempDir, listOf(Path.of("/lib/a.jar")), listOf(srcA))
        val before = manager.getConfigurationFingerprint()

        manager.updateWorkspaceModel(tempDir, listOf(Path.of("/lib/a.jar")), listOf(srcA, srcB))
        val after = manager.getConfigurationFingerprint()

        assertNotEquals(before, after)
        assertEquals(2, computeCount.get())
    }

    @Test
    fun `initializing the workspace invalidates the fingerprint`() {
        val manager = newManager()
        val before = manager.getConfigurationFingerprint()

        tempDir.resolve("src/main/groovy").toFile().mkdirs()
        manager.initializeWorkspace(tempDir)
        val after = manager.getConfigurationFingerprint()

        assertNotEquals(before, after)
        assertEquals(2, computeCount.get())
    }

    @Test
    fun `returning to the same fingerprint does not revive captured compiler inputs`() {
        val manager = newManager()
        val firstClasspath = listOf(tempDir.resolve("first.jar"))
        manager.updateDependencies(firstClasspath)
        val original = manager.captureCompilerInputs(tempDir.resolve("Example.groovy").toUri(), "class Example {}")
        assertTrue(manager.isCurrent(original))

        manager.updateDependencies(listOf(tempDir.resolve("second.jar")))
        manager.updateDependencies(firstClasspath)
        val current = manager.captureCompilerInputs(tempDir.resolve("Example.groovy").toUri(), "class Example {}")

        assertEquals(original.fingerprint, current.fingerprint)
        assertEquals(original.classpath, current.classpath)
        assertFalse(manager.isCurrent(original))
        assertTrue(manager.isCurrent(current))
    }

    @Test
    fun `a fingerprint callback changing configuration cannot relabel captured compiler inputs`() {
        val before = listOf(tempDir.resolve("before.jar"))
        val after = listOf(tempDir.resolve("after.jar"))
        lateinit var manager: WorkspaceManager
        manager = WorkspaceManager { dependencies, roots ->
            manager.updateDependencies(after)
            ConfigurationFingerprint.compute(dependencies, roots)
        }
        manager.updateDependencies(before)

        val captured = manager.captureCompilerInputs(tempDir.resolve("Example.groovy").toUri(), "class Example {}")

        assertEquals(before, captured.classpath)
        assertEquals(ConfigurationFingerprint.compute(before, emptyList()), captured.fingerprint)
        assertEquals(after, manager.getDependencyClasspath())
        assertFalse(manager.isCurrent(captured))
    }

    @Test
    fun `installing a different classpath order reports a changed workspace model`() {
        val manager = newManager()
        val first = tempDir.resolve("first.jar")
        val second = tempDir.resolve("second.jar")
        val sources = tempDir.resolve("src").also { it.toFile().mkdirs() }
        manager.updateWorkspaceModel(tempDir, listOf(first, second), listOf(sources))
        val originalFingerprint = manager.getConfigurationFingerprint()

        val changed = manager.updateWorkspaceModel(tempDir, listOf(second, first), listOf(sources))

        // A false return tells the facade to retain old classpath services and derived artifacts.
        val installed = manager.getDependencyClasspath()
        if (installed != listOf(first, second)) {
            assertTrue(changed, "An installed classpath change must trigger facade invalidation")
            assertEquals(listOf(second, first), installed)
            assertNotEquals(originalFingerprint, manager.getConfigurationFingerprint())
        } else {
            assertEquals(originalFingerprint, manager.getConfigurationFingerprint())
        }
    }
}
