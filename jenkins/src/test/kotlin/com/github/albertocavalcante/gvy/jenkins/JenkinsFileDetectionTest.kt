// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests for Jenkins file detection based on patterns.
 */
class JenkinsFileDetectionTest {

    /** The root of the `file:///workspace/...` URIs below. */
    private val workspace = WorkspaceRoots.of(Path.of("/workspace"))

    @Test
    fun `should detect Jenkinsfile by default pattern`() {
        val detector = JenkinsFileDetector()

        assertTrue(detector.isJenkinsFile(URI.create("file:///workspace/Jenkinsfile"), workspace))
        assertTrue(detector.isJenkinsFile(URI.create("file:///workspace/folder/Jenkinsfile"), workspace))
    }

    @Test
    fun `should not detect regular groovy files as Jenkins files`() {
        val detector = JenkinsFileDetector()

        assertFalse(detector.isJenkinsFile(URI.create("file:///workspace/Script.groovy"), workspace))
        assertFalse(detector.isJenkinsFile(URI.create("file:///workspace/build.gradle"), workspace))
    }

    @Test
    fun `should detect custom patterns when configured`() {
        val detector = JenkinsFileDetector(
            patterns = listOf("Jenkinsfile", "*.jenkins", "pipelines/*.groovy"),
        )

        assertTrue(detector.isJenkinsFile(URI.create("file:///workspace/Jenkinsfile"), workspace))
        assertTrue(detector.isJenkinsFile(URI.create("file:///workspace/build.jenkins"), workspace))
        assertTrue(detector.isJenkinsFile(URI.create("file:///workspace/pipelines/deploy.groovy"), workspace))
    }

    @Test
    fun `should not match files outside configured patterns`() {
        val detector = JenkinsFileDetector(
            patterns = listOf("Jenkinsfile", "*.jenkins"),
        )

        assertTrue(detector.isJenkinsFile(URI.create("file:///workspace/Jenkinsfile"), workspace))
        assertTrue(detector.isJenkinsFile(URI.create("file:///workspace/test.jenkins"), workspace))
        assertFalse(detector.isJenkinsFile(URI.create("file:///workspace/deploy.groovy"), workspace))
    }

    @Test
    fun `should handle empty patterns list`() {
        val detector = JenkinsFileDetector(patterns = emptyList())

        assertFalse(detector.isJenkinsFile(URI.create("file:///workspace/Jenkinsfile"), workspace))
        assertFalse(detector.isJenkinsFile(URI.create("file:///workspace/test.groovy"), workspace))
    }

    @Test
    fun `should return false for untitled URI scheme without crashing`() {
        val detector = JenkinsFileDetector()

        // VSCode sends untitled: URIs for unsaved documents
        assertFalse(detector.isJenkinsFile(URI.create("untitled:Untitled-1"), workspace))
        assertFalse(detector.isJenkinsFile(URI.create("untitled:Untitled-42"), workspace))
    }

    @Test
    fun `should return false for vscode-notebook URI scheme without crashing`() {
        val detector = JenkinsFileDetector()

        assertFalse(detector.isJenkinsFile(URI.create("vscode-notebook-cell://path/notebook.ipynb"), workspace))
    }

    @Test
    fun `should return false for http URI scheme without crashing`() {
        val detector = JenkinsFileDetector()

        assertFalse(detector.isJenkinsFile(URI.create("http://example.com/Jenkinsfile"), workspace))
        assertFalse(detector.isJenkinsFile(URI.create("https://example.com/Jenkinsfile"), workspace))
    }

    @Test
    fun `default patterns match every file the editor treats as a Jenkinsfile`() {
        val detector = JenkinsFileDetector()

        listOf(
            "file:///workspace/Jenkinsfile.prod",
            "file:///workspace/ci/Jenkinsfile-release",
            "file:///workspace/Jenkinsfile_dev",
            "file:///workspace/Jenkinsfile.groovy",
            "file:///workspace/deploy.jenkinsfile",
            "file:///workspace/release.Jenkinsfile",
            "file:///workspace/vars/buildApp.groovy",
        ).forEach { uri ->
            assertTrue(detector.isJenkinsFile(URI.create(uri), workspace), "expected Jenkins file: $uri")
        }
    }

    @Test
    fun `default patterns do not claim shared library classes or other groovy files`() {
        val detector = JenkinsFileDetector()

        listOf(
            "file:///workspace/src/org/example/BuildHelper.groovy",
            "file:///workspace/resources/org/example/script.groovy",
            "file:///workspace/vars/nested/helper.groovy",
            "file:///workspace/src/org/example/JenkinsfileParser.groovy",
            "file:///workspace/test/JenkinsfileTest.groovy",
            "file:///workspace/build.gradle",
        ).forEach { uri ->
            assertFalse(detector.isJenkinsFile(URI.create(uri), workspace), "expected plain Groovy: $uri")
        }
    }

    /**
     * Patterns containing `/` match the path relative to the workspace root (#2736); file-name patterns match at any
     * depth. Paths are built from a temporary directory so the separators are the platform's own.
     */
    @Nested
    inner class WorkspaceRelativePatterns {
        @TempDir
        lateinit var tempDir: Path

        private val root: Path get() = tempDir.resolve("ws")

        private fun JenkinsFileDetector.matches(relativePath: String, workspaceRoot: Path = root): Boolean =
            isJenkinsFile(workspaceRoot.resolve(relativePath).toUri(), WorkspaceRoots.of(workspaceRoot))

        private fun JenkinsFileDetector.matchesPath(file: Path, workspaceRoot: Path? = root): Boolean =
            isJenkinsFile(file.toUri(), WorkspaceRoots.of(workspaceRoot))

        @Test
        fun `default patterns match pipeline names at any depth and vars scripts only at the root`() {
            val detector = JenkinsFileDetector()

            assertTrue(detector.matches("Jenkinsfile"), "root Jenkinsfile")
            assertTrue(detector.matches("ci/Jenkinsfile"), "nested Jenkinsfile, matched by its name")
            assertTrue(detector.matches("vars/x.groovy"), "root vars script")
            assertFalse(detector.matches("test/vars/x.groovy"), "vars directory under test/")
            assertFalse(detector.matches("src/main/groovy/com/acme/vars/Y.groovy"), "vars package in a source set")
        }

        @Test
        fun `a workspace whose own path contains vars does not make its root files vars scripts`() {
            val detector = JenkinsFileDetector()
            val projectsVars = tempDir.resolve("projects").resolve("vars")

            assertFalse(detector.matches("demo.groovy", workspaceRoot = projectsVars))
            assertTrue(detector.matches("vars/demo.groovy", workspaceRoot = projectsVars))
        }

        @Test
        fun `files outside the workspace never match a pattern containing a slash`() {
            val detector = JenkinsFileDetector()
            val outside = tempDir.resolve("elsewhere")

            assertFalse(detector.matchesPath(outside.resolve("vars/x.groovy")), "vars script outside the root")
            assertTrue(detector.matchesPath(outside.resolve("Jenkinsfile")), "file-name patterns still match")
        }

        @Test
        fun `without a workspace root only file-name patterns match`() {
            val detector = JenkinsFileDetector()

            assertFalse(detector.matchesPath(root.resolve("vars/x.groovy"), workspaceRoot = null))
            assertTrue(detector.matchesPath(root.resolve("Jenkinsfile"), workspaceRoot = null))
        }

        @Test
        fun `a literal pattern containing a directory matches that workspace path`() {
            val detector = JenkinsFileDetector(listOf("ci/build.groovy"))

            assertTrue(detector.matches("ci/build.groovy"))
            assertFalse(detector.matches("other/build.groovy"))
            assertFalse(detector.matches("build.groovy"))
            assertFalse(detector.matches("nested/ci/build.groovy"))
        }

        @Test
        fun `a leading recursive segment matches vars directories at any depth, the root included`() {
            val detector = JenkinsFileDetector(listOf("**/vars/*.groovy"))

            assertTrue(detector.matches("vars/x.groovy"))
            assertTrue(detector.matches("test/vars/x.groovy"))
            assertTrue(detector.matches("src/main/groovy/com/acme/vars/Y.groovy"))
            assertFalse(detector.matches("vars/nested/x.groovy"))
            assertFalse(detector.matchesPath(tempDir.resolve("elsewhere/vars/x.groovy")))
        }

        @Test
        fun `an inner recursive segment also matches no directories`() {
            val detector = JenkinsFileDetector(listOf("ci/**/build.groovy"))

            assertTrue(detector.matches("ci/build.groovy"))
            assertTrue(detector.matches("ci/a/b/build.groovy"))
            assertFalse(detector.matches("other/build.groovy"))
        }

        @Test
        fun `a recursive file-name pattern matches at the root and below`() {
            val detector = JenkinsFileDetector(listOf("**/Jenkinsfile"))

            assertTrue(detector.matches("Jenkinsfile"))
            assertTrue(detector.matches("a/b/Jenkinsfile"))
            assertFalse(detector.matchesPath(tempDir.resolve("elsewhere/Jenkinsfile")))
        }

        @Test
        fun `absolute patterns match the absolute path with or without a workspace root`() {
            val pipelines = tempDir.resolve("pipelines")
            val absoluteDir = pipelines.toAbsolutePath().toString().replace('\\', '/')
            val glob = JenkinsFileDetector(listOf("$absoluteDir/*.groovy"))
            val literal = JenkinsFileDetector(listOf("$absoluteDir/deploy.groovy"))

            assertTrue(glob.matchesPath(pipelines.resolve("deploy.groovy")))
            assertTrue(glob.matchesPath(pipelines.resolve("deploy.groovy"), workspaceRoot = null))
            assertFalse(glob.matchesPath(root.resolve("deploy.groovy")))
            assertTrue(literal.matchesPath(pipelines.resolve("deploy.groovy"), workspaceRoot = null))
            assertFalse(literal.matchesPath(pipelines.resolve("release.groovy"), workspaceRoot = null))
        }

        @Test
        fun `a workspace root reached through a symbolic link still matches`() {
            val realRoot = Files.createDirectories(tempDir.resolve("real"))
            val linkedRoot = tempDir.resolve("linked")
            val linked = runCatching { Files.createSymbolicLink(linkedRoot, realRoot) }.isSuccess
            assumeTrue(linked, "symbolic links are unavailable")
            Files.createDirectories(realRoot.resolve("vars"))
            Files.createDirectories(realRoot.resolve("test/vars"))
            val detector = JenkinsFileDetector()

            assertTrue(detector.matchesPath(realRoot.resolve("vars/x.groovy"), workspaceRoot = linkedRoot))
            assertTrue(detector.matchesPath(linkedRoot.resolve("vars/x.groovy"), workspaceRoot = realRoot))
            assertFalse(detector.matchesPath(realRoot.resolve("test/vars/x.groovy"), workspaceRoot = linkedRoot))
        }

        @Test
        fun `in a multi-folder workspace each file matches relative to the folder that contains it`() {
            val detector = JenkinsFileDetector()
            val app = tempDir.resolve("app")
            val library = tempDir.resolve("jenkins-lib")
            val roots = WorkspaceRoots(listOf(app, library))

            assertTrue(detector.isJenkinsFile(library.resolve("vars/deploy.groovy").toUri(), roots))
            assertTrue(detector.isJenkinsFile(app.resolve("vars/build.groovy").toUri(), roots))
            assertFalse(detector.isJenkinsFile(library.resolve("test/vars/x.groovy").toUri(), roots))
            assertFalse(detector.isJenkinsFile(tempDir.resolve("other/vars/x.groovy").toUri(), roots))
        }

        @Test
        fun `nested workspace folders match relative to the innermost one`() {
            val detector = JenkinsFileDetector()
            val outer = tempDir.resolve("mono")
            val inner = outer.resolve("libs/pipeline-lib")
            val roots = WorkspaceRoots(listOf(outer, inner))

            assertTrue(detector.isJenkinsFile(inner.resolve("vars/deploy.groovy").toUri(), roots))
            assertTrue(detector.isJenkinsFile(outer.resolve("vars/build.groovy").toUri(), roots))
            assertFalse(detector.isJenkinsFile(inner.resolve("test/vars/x.groovy").toUri(), roots))
        }

        @Test
        fun `a leading current-folder prefix is ignored`() {
            val detector = JenkinsFileDetector(listOf("./ci/build.groovy", "./pipelines/*.groovy"))

            assertTrue(detector.matches("ci/build.groovy"))
            assertTrue(detector.matches("pipelines/release.groovy"))
            assertFalse(detector.matches("nested/ci/build.groovy"))
        }

        @Test
        fun `an invalid glob never matches and does not affect the other patterns`() {
            val detector = JenkinsFileDetector(listOf("ci/[*.groovy", "Jenkinsfile"))

            assertFalse(detector.matches("ci/[x.groovy"))
            assertTrue(detector.matches("Jenkinsfile"))
        }

        @Test
        @EnabledOnOs(OS.WINDOWS)
        fun `Windows separators in the file path match patterns written with a slash`() {
            val detector = JenkinsFileDetector(listOf("vars/*.groovy", "ci/build.groovy"))

            assertTrue(detector.matches("vars\\x.groovy"))
            assertTrue(detector.matches("ci\\build.groovy"))
            assertFalse(detector.matches("test\\vars\\x.groovy"))
        }
    }
}
