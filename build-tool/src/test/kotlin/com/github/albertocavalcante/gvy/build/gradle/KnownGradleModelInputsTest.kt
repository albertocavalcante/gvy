// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import com.github.albertocavalcante.gvy.build.KnownBuildInputs
import io.mockk.every
import io.mockk.mockk
import org.gradle.tooling.model.DomainObjectSet
import org.gradle.tooling.model.GradleProject
import org.gradle.tooling.model.UnsupportedMethodException
import org.gradle.tooling.model.gradle.GradleScript
import org.gradle.tooling.model.idea.IdeaModule
import org.gradle.tooling.model.idea.IdeaProject
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class KnownGradleModelInputsTest {
    @Test
    fun `extracts project directories and custom scripts independently`() {
        val module = mockk<IdeaModule>()
        val project = mockk<GradleProject>()
        val script = mockk<GradleScript>()
        every { module.gradleProject } returns project
        every { project.projectDirectory } returns Path.of("/workspace/nested").toFile()
        every { project.buildScript } returns script
        every { script.sourceFile } returns Path.of("/workspace/nested/custom.gradle.kts").toFile()
        val inputs = modelBuildInputs(ideaProject(module), Path.of("/workspace"))
        assertEquals(listOf(Path.of("/workspace/nested")), inputs.projectDirectories)
        assertEquals(listOf(Path.of("/workspace/nested/custom.gradle.kts")), inputs.buildScripts)
    }

    @Test
    fun `older provider can omit a project directory while retaining its script`() {
        val module = mockk<IdeaModule>()
        val project = mockk<GradleProject>()
        val script = mockk<GradleScript>()
        every { module.gradleProject } returns project
        every { project.projectDirectory } throws UnsupportedMethodException("not supported")
        every { project.buildScript } returns script
        every { script.sourceFile } returns Path.of("/workspace/custom.gradle").toFile()
        val inputs = modelBuildInputs(ideaProject(module), Path.of("/workspace"))
        assertEquals(emptyList(), inputs.projectDirectories)
        assertEquals(listOf(Path.of("/workspace/custom.gradle")), inputs.buildScripts)
    }

    @Test
    fun `older provider can omit the script while retaining its project directory`() {
        val module = mockk<IdeaModule>()
        val project = mockk<GradleProject>()
        every { module.gradleProject } returns project
        every { project.projectDirectory } returns Path.of("/workspace/nested").toFile()
        every { project.buildScript } throws UnsupportedMethodException("not supported")
        val inputs = modelBuildInputs(ideaProject(module), Path.of("/workspace"))
        assertEquals(listOf(Path.of("/workspace/nested")), inputs.projectDirectories)
        assertEquals(emptyList(), inputs.buildScripts)
    }

    @Test
    fun `external project and script paths are not tracked`() {
        val module = mockk<IdeaModule>()
        val project = mockk<GradleProject>()
        val script = mockk<GradleScript>()
        every { module.gradleProject } returns project
        every { project.projectDirectory } returns Path.of("/other/build").toFile()
        every { project.buildScript } returns script
        every { script.sourceFile } returns Path.of("/other/build/custom.gradle").toFile()
        val inputs = modelBuildInputs(ideaProject(module), Path.of("/workspace"))
        assertEquals(emptyList(), inputs.projectDirectories)
        assertEquals(emptyList(), inputs.buildScripts)
    }

    @Test
    fun `canonical inputs under a symlinked workspace root are kept under the client root`(@TempDir tempDir: Path) {
        val real = Files.createDirectories(tempDir.resolve("real"))
        val nested = Files.createDirectories(real.resolve("nested"))
        val script = Files.createFile(nested.resolve("custom.gradle"))
        val link = tempDir.resolve("link")
        try {
            Files.createSymbolicLink(link, real)
        } catch (e: UnsupportedOperationException) {
            assumeTrue(false, "Symbolic links are unsupported: $e")
        } catch (e: IOException) {
            assumeTrue(false, "Symbolic links are unavailable: $e")
        }
        val module = mockk<IdeaModule>()
        val project = mockk<GradleProject>()
        val buildScript = mockk<GradleScript>()
        every { module.gradleProject } returns project
        every { project.projectDirectory } returns nested.toRealPath().toFile()
        every { project.buildScript } returns buildScript
        every { buildScript.sourceFile } returns script.toRealPath().toFile()

        val inputs = modelBuildInputs(ideaProject(module), link)

        assertEquals(listOf(link.resolve("nested")), inputs.projectDirectories)
        assertEquals(listOf(link.resolve("nested/custom.gradle")), inputs.buildScripts)
    }

    @Test
    fun `a subproject reached through a symlink keeps the spelling under the root`(@TempDir tempDir: Path) {
        val root = Files.createDirectories(tempDir.resolve("root"))
        val shared = Files.createDirectories(tempDir.resolve("shared"))
        val script = Files.createFile(shared.resolve("build.gradle"))
        val sub = root.resolve("sub")
        try {
            Files.createSymbolicLink(sub, shared)
        } catch (e: UnsupportedOperationException) {
            assumeTrue(false, "Symbolic links are unsupported: $e")
        } catch (e: IOException) {
            assumeTrue(false, "Symbolic links are unavailable: $e")
        }
        val module = mockk<IdeaModule>()
        val project = mockk<GradleProject>()
        val buildScript = mockk<GradleScript>()
        every { module.gradleProject } returns project
        // Gradle normalizes subproject paths without resolving the symlink.
        every { project.projectDirectory } returns sub.toFile()
        every { project.buildScript } returns buildScript
        every { buildScript.sourceFile } returns sub.resolve(script.fileName).toFile()

        val inputs = modelBuildInputs(ideaProject(module), root)

        assertEquals(listOf(sub.toAbsolutePath().normalize()), inputs.projectDirectories)
        assertEquals(listOf(sub.resolve("build.gradle").toAbsolutePath().normalize()), inputs.buildScripts)
    }

    @Test
    fun `a symlinked subproject under a symlinked root is kept under the client root`(@TempDir tempDir: Path) {
        val realRoot = Files.createDirectories(tempDir.resolve("real/ws"))
        val shared = Files.createDirectories(tempDir.resolve("real/shared"))
        val link = tempDir.resolve("link")
        try {
            Files.createSymbolicLink(realRoot.resolve("sub"), shared)
            Files.createSymbolicLink(link, realRoot)
        } catch (e: UnsupportedOperationException) {
            assumeTrue(false, "Symbolic links are unsupported: $e")
        } catch (e: IOException) {
            assumeTrue(false, "Symbolic links are unavailable: $e")
        }
        val module = mockk<IdeaModule>()
        val project = mockk<GradleProject>()
        every { module.gradleProject } returns project
        // Gradle reports the canonical root with the subproject's symlink left in place.
        every { project.projectDirectory } returns realRoot.toRealPath().resolve("sub").toFile()
        every { project.buildScript } returns null

        val inputs = modelBuildInputs(ideaProject(module), link)

        assertEquals(listOf(link.toAbsolutePath().normalize().resolve("sub")), inputs.projectDirectories)
    }

    @Test
    fun `model inputs defensively copy their collections`() {
        val directories = mutableListOf(Path.of("/workspace/nested"))
        val inputs = KnownBuildInputs(directories, emptyList())
        directories.clear()
        assertEquals(1, inputs.projectDirectories.size)
        assertFailsWith<UnsupportedOperationException> { (inputs.projectDirectories as MutableList).clear() }
    }

    private fun ideaProject(module: IdeaModule): IdeaProject {
        val modules = mockk<DomainObjectSet<IdeaModule>>()
        every { modules.iterator() } answers { mutableListOf(module).iterator() }
        val result = mockk<IdeaProject>()
        every { result.modules } returns modules
        return result
    }
}
