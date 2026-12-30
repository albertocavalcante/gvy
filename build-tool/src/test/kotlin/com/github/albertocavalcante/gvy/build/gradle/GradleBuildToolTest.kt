// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import com.github.albertocavalcante.gvy.build.ExecutionAuthoritySource
import com.github.albertocavalcante.gvy.build.TestEnvironment
import com.github.albertocavalcante.gvy.build.TestResources
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.gradle.tooling.GradleConnectionException
import org.gradle.tooling.GradleConnector
import org.gradle.tooling.ModelBuilder
import org.gradle.tooling.ProjectConnection
import org.gradle.tooling.model.idea.IdeaProject
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class GradleBuildToolTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `should resolve dependencies from gradle project using test resources`(): Unit = withGradleFixture {
            resolver,
            root,
        ->
        val resolution = resolver.resolve(root, null)
        val dependencies = resolution.dependencies
        val sourceDirs = resolution.sourceDirectories

        // Both declared dependencies must resolve to the synthetic local repository.
        assertEquals(fixtureJars(root), dependencies.toSet())
        assertTrue(dependencies.all { Files.isRegularFile(it) })

        assertTrue(
            sourceDirs.any {
                it.endsWith(Paths.get("src", "main", "groovy")) || it.endsWith(
                    Paths.get(
                        "src",
                        "main",
                        "java",
                    ),
                )
            },
            "Should include main source directory (src/main/groovy or src/main/java). Found: $sourceDirs",
        )
    }

    @Test
    fun `should handle non-gradle project gracefully`() {
        // This test requires Gradle Tooling API
        assumeFalse(TestEnvironment.isRunningInBazel, "Skipped in Bazel: requires Gradle Tooling API")

        val resolver = GradleBuildTool(authority = ExecutionAuthoritySource.GRANTED)
        val nonGradleProject = TestResources.getNonGradleProject()

        val resolution = resolver.resolve(nonGradleProject, null)

        assertTrue(resolution.dependencies.isEmpty(), "Should return empty list for non-Gradle project")
        assertTrue(resolution.sourceDirectories.isEmpty(), "Should return no source directories for non-Gradle project")
    }

    @Test
    fun `should handle non-existent project gracefully`() {
        // This test requires Gradle Tooling API
        assumeFalse(TestEnvironment.isRunningInBazel, "Skipped in Bazel: requires Gradle Tooling API")

        val resolver = GradleBuildTool(authority = ExecutionAuthoritySource.GRANTED)
        val nonExistentProject = Paths.get("non-existent-project")

        val resolution = resolver.resolve(nonExistentProject, null)

        assertTrue(resolution.dependencies.isEmpty(), "Should return empty list for non-existent project")
        assertTrue(
            resolution.sourceDirectories.isEmpty(),
            "Should return no source directories for non-existent project",
        )
    }

    @Test
    fun `should generate correct coverage command`() {
        val tool = GradleBuildTool()
        val project = Paths.get(".")

        val command = tool.getCoverageCommand(project, "com.example.Test", "testMethod")

        assertTrue(command.args.contains("test"), "Command should include test task")
        assertTrue(command.args.contains("--tests"), "Command should include --tests flag")
        assertTrue(command.args.contains("com.example.Test.testMethod"), "Command should target specific test")
        assertFalse(command.args.contains("jacocoTestReport"), "The report is a separate optional step")
    }

    @Test
    fun `coverage report is a separate jacocoTestReport command`() {
        val report = GradleBuildTool().getCoverageReportCommand(Paths.get("."))

        assertEquals(listOf("jacocoTestReport", "-x", "test"), report.args)
    }

    @Test
    fun `should generate correct coverage command for full suite`() {
        val tool = GradleBuildTool()
        val project = Paths.get(".")

        // when test is null, it means full suite
        val command = tool.getCoverageCommand(project, "com.example.Test", null)

        assertTrue(command.args.contains("test"), "Command should include test task")
        assertTrue(command.args.contains("--tests"), "Command should include --tests flag")
        assertTrue(command.args.contains("com.example.Test"), "Command should target suite")
        assertFalse(command.args.contains("jacocoTestReport"), "The report is a separate optional step")
    }

    @Test
    fun `getDependencyMetadata should return dependencies with metadata`(): Unit = withGradleFixture { tool, root ->
        val metadata = tool.getDependencyMetadata(root)

        assertEquals(
            mapOf("org.apache.groovy:groovy" to GROOVY_VERSION, "org.apache.commons:commons-lang3" to COMMONS_VERSION),
            metadata.associate { it.name to it.version },
        )
        assertEquals(fixtureJars(root), metadata.map { Path.of(URI(it.path)) }.toSet())
        metadata.forEach { dependency ->
            assertTrue(dependency.path.startsWith("file://"), "Dependency path should be a file URI")
            assertTrue(
                dependency.scope in listOf("compile", "runtime", "test", "provided"),
                "Scope should be normalized to standard value, got: ${dependency.scope}",
            )
        }
    }

    @Test
    fun `getDependencyMetadata returns empty when the model is rejected`() {
        val project = Paths.get("src/test/resources/non-gradle-project")
        val connection = mockk<ProjectConnection>()
        val model = mockk<ModelBuilder<IdeaProject>>()
        every { connection.model(IdeaProject::class.java) } returns model
        every { model.withCancellationToken(any()) } returns model
        every { model.withArguments(*anyVararg()) } returns model
        every { model.setJvmArguments(*anyVararg<String>()) } returns model
        every { model.get() } throws GradleConnectionException("deliberate model rejection")

        var acquired = 0
        var released = 0
        val factory = object : LeasingConnectionFactory {
            override fun getConnection(projectDir: Path, gradleUserHomeDir: File?): ProjectConnection =
                error("the dependency tree must lease the connection, not take a bare one")

            override fun acquire(projectDir: Path, gradleUserHomeDir: File?): ConnectionLease {
                acquired++
                return ConnectionLease(connection) { released++ }
            }
        }

        val metadata = GradleBuildTool(
            connectionFactory = factory,
            authority = ExecutionAuthoritySource.GRANTED,
        ).getDependencyMetadata(project)

        assertTrue(metadata.isEmpty())
        assertEquals(1, acquired)
        assertEquals(1, released, "the lease must be released after the rejected fetch")
        verify(exactly = 1) { connection.model(IdeaProject::class.java) }
        verify(exactly = 1) { model.get() }
    }

    @Test
    fun `getDependencyMetadata should deduplicate dependencies across modules`(): Unit =
        withGradleFixture(duplicateModule = true) { tool, root ->
            val metadata = tool.getDependencyMetadata(root)
            val paths = metadata.map { it.path }

            val expected = fixtureJars(root) + setOf(root.resolve("repo/example/test/shared-only/1/shared-only-1.jar"))
            assertEquals(expected, paths.map { Path.of(URI(it)) }.toSet())
            assertEquals(paths.distinct().size, paths.size, "Dependencies shared by both modules should be unique")
        }

    private fun withGradleFixture(duplicateModule: Boolean = false, test: (GradleBuildTool, Path) -> Unit) {
        assumeFalse(TestEnvironment.isRunningInBazel, "Skipped in Bazel: requires Gradle Tooling API")
        val installation = Path.of(requireNotNull(System.getProperty("gvy.gradle.scoped.test.installation")))
        val userHome = Files.createDirectories(
            Path.of(requireNotNull(System.getProperty("gvy.gradle.scoped.test.home"))),
        )
        val root = Files.createDirectories(temporaryDirectory.resolve("project")).toRealPath()
        val source = TestResources.getTestGradleProject()
        Files.copy(source.resolve("settings.gradle"), root.resolve("settings.gradle"))
        Files.copy(source.resolve("build.gradle"), root.resolve("build.gradle"))
        check(source.resolve("src").toFile().copyRecursively(root.resolve("src").toFile()))

        val repository = root.resolve("repo")
        writeMavenFixtureModule(repository, "org.apache.groovy", "groovy", GROOVY_VERSION)
        writeMavenFixtureModule(repository, "org.apache.commons", "commons-lang3", COMMONS_VERSION)
        if (duplicateModule) {
            val shared = Files.createDirectories(root.resolve("shared"))
            Files.copy(source.resolve("build.gradle"), shared.resolve("build.gradle"))
            writeMavenFixtureModule(repository, "example.test", "shared-only", "1")
            Files.writeString(
                shared.resolve("build.gradle"),
                "\ndependencies { implementation 'example.test:shared-only:1' }\n",
                StandardOpenOption.APPEND,
            )
            Files.writeString(root.resolve("settings.gradle"), "\ninclude 'shared'\n", StandardOpenOption.APPEND)
        }

        // The running Gradle installation and its test-only home keep the model query independent of downloads
        // and any user init scripts. The fixture itself explicitly sets Gradle's offline mode.
        val connector = GradleConnector.newConnector().useInstallation(installation.toFile())
            .useGradleUserHomeDir(userHome.toFile()).forProjectDirectory(root.toFile())
        connector.connect().use { connection ->
            val tool = GradleBuildTool(
                connectionFactory = GradleConnectionFactory { _, _ -> connection },
                javaHome = Path.of(System.getProperty("java.home")),
                daemonSettings = GradleDaemonSettings(daemonIdleTimeout = 1.seconds),
                authority = ExecutionAuthoritySource.GRANTED,
            )
            test(tool, root)
        }
    }

    private fun fixtureJars(root: Path): Set<Path> = setOf(
        root.resolve("repo/org/apache/groovy/groovy/$GROOVY_VERSION/groovy-$GROOVY_VERSION.jar"),
        root.resolve("repo/org/apache/commons/commons-lang3/$COMMONS_VERSION/commons-lang3-$COMMONS_VERSION.jar"),
    )

    private companion object {
        const val GROOVY_VERSION = "4.0.28"
        const val COMMONS_VERSION = "3.17.0"
    }
}
