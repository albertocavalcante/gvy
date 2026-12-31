// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.integration

import com.github.albertocavalcante.gvy.build.ExecutionAuthoritySource
import com.github.albertocavalcante.gvy.build.ResolutionStatus
import com.github.albertocavalcante.gvy.build.WorkspaceResolution
import com.github.albertocavalcante.gvy.build.gradle.GradleBuildTool
import com.github.albertocavalcante.gvy.build.gradle.GradleConnectionFactory
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import kotlinx.coroutines.test.runTest
import org.gradle.tooling.GradleConnector
import org.gradle.tooling.ProjectConnection
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry
import javax.tools.ToolProvider
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Resolves a Gradle project through the Tooling API without any network access.
 *
 * The project, the one external dependency it declares and the Gradle distribution are all local:
 * - the dependency is a tiny jar generated with the JDK compiler into a file-based Maven repository;
 * - the Tooling API runs the Gradle installation that executes this test task, not a downloaded distribution.
 *
 * A previous version resolved real artifacts from Maven Central and intermittently saw
 * "Resolved 0 dependencies" on CI runners.
 */
class GradleDependencyIntegrationTest {

    @TempDir
    lateinit var temporaryDirectory: Path

    private val connections = CopyOnWriteArrayList<ProjectConnection>()

    @AfterEach
    fun closeConnections() {
        connections.forEach(ProjectConnection::close)
    }

    @Test
    fun `should initialize workspace and resolve dependencies for compilation`(): Unit =
        runTest(timeout = kotlin.time.Duration.parse("3m")) {
            val fixture = createFixture()
            val compilationService = GroovyCompilationService(GradleDependencyIntegrationTest::class.java.classLoader)

            compilationService.workspaceManager.initializeWorkspace(fixture.projectDir)
            val resolution = fixture.resolve()
            assertResolvedCleanly(resolution)
            compilationService.workspaceManager.updateWorkspaceModel(
                fixture.projectDir,
                resolution.dependencies,
                resolution.sourceDirectories,
            )

            val dependencies = compilationService.workspaceManager.getDependencyClasspath()
            assertEquals(
                listOf(fixture.dependencyJar.toRealPath()),
                dependencies.map { it.toRealPath() },
                "The compilation classpath should contain exactly the generated dependency jar",
            )
        }

    @Test
    fun `should compile groovy code with external dependencies`(): Unit =
        runTest(timeout = kotlin.time.Duration.parse("3m")) {
            val fixture = createFixture()
            val compilationService = GroovyCompilationService(GradleDependencyIntegrationTest::class.java.classLoader)

            compilationService.workspaceManager.initializeWorkspace(fixture.projectDir)
            val resolution = fixture.resolve()
            assertResolvedCleanly(resolution)
            compilationService.workspaceManager.updateWorkspaceModel(
                fixture.projectDir,
                resolution.dependencies,
                resolution.sourceDirectories,
            )

            val groovyCode = """
            import $PACKAGE_NAME.$CLASS_NAME

            class DependencyHarness {
                String shout(String input) {
                    return $CLASS_NAME.shout(input)
                }
            }
            """.trimIndent()

            val uri = fixture.projectDir.resolve("src/main/groovy/DependencyHarness.groovy").toUri()
            val result = compilationService.compile(uri, groovyCode)
            val diagnostics = result.diagnostics.joinToString { "${it.severity}: ${it.message}" }

            assertNotNull(result.ast, "AST should be generated")
            assertTrue(
                result.isSuccess,
                "Code using the generated dependency should compile; diagnostics: $diagnostics",
            )
            assertEquals(1, compilationService.workspaceManager.getDependencyClasspath().size)
        }

    /** A resolution failure must surface as a status, never as a silent empty classpath. */
    private fun assertResolvedCleanly(resolution: WorkspaceResolution) {
        assertIs<ResolutionStatus.Success>(resolution.status, "Resolution should succeed: ${resolution.status}")
        assertTrue(resolution.dependencies.isNotEmpty(), "Dependencies should be resolved")
        assertTrue(resolution.sourceDirectories.isNotEmpty(), "Source directories should be resolved")
    }

    private class Fixture(val projectDir: Path, val dependencyJar: Path, private val tool: GradleBuildTool) {
        fun resolve(): WorkspaceResolution = tool.resolve(projectDir, null)
    }

    private fun createFixture(): Fixture {
        // Not available under Bazel's sandbox, which supplies no Gradle installation.
        val installationProperty = System.getProperty(INSTALLATION_PROPERTY)
        assumeTrue(installationProperty != null, "No Gradle installation available to the test")
        val installation = Path.of(requireNotNull(installationProperty))

        val repository = Files.createDirectories(temporaryDirectory.resolve("maven-repo"))
        val jar = publishDependency(repository)
        val projectDir = Files.createDirectories(temporaryDirectory.resolve("project"))
        projectDir.resolve("settings.gradle").writeText("rootProject.name = 'hermetic-gradle-project'\n")
        projectDir.resolve("build.gradle").writeText(
            """
            plugins {
                id 'groovy'
            }

            repositories {
                maven { url = uri('${repository.toUri()}') }
            }

            dependencies {
                implementation '$GROUP:$ARTIFACT:$VERSION'
            }
            """.trimIndent() + "\n",
        )
        Files.createDirectories(projectDir.resolve("src/main/groovy"))

        // Run the Gradle installation that executes this test instead of downloading a distribution.
        val factory = GradleConnectionFactory { directory, _ ->
            GradleConnector.newConnector()
                .useInstallation(installation.toFile())
                .forProjectDirectory(directory.toFile())
                .connect()
                .also(connections::add)
        }
        return Fixture(
            projectDir,
            jar,
            GradleBuildTool(connectionFactory = factory, authority = ExecutionAuthoritySource.GRANTED),
        )
    }

    /** Writes `GROUP:ARTIFACT:VERSION` (a jar with one compiled class, and a POM) into a file-based repository. */
    private fun publishDependency(repository: Path): Path {
        val classBytes = compileClass()
        val directory = Files.createDirectories(repository.resolve("${GROUP.replace('.', '/')}/$ARTIFACT/$VERSION"))
        val jar = directory.resolve("$ARTIFACT-$VERSION.jar")
        JarOutputStream(Files.newOutputStream(jar)).use { out ->
            out.putNextEntry(ZipEntry("${PACKAGE_NAME.replace('.', '/')}/$CLASS_NAME.class"))
            out.write(classBytes)
            out.closeEntry()
        }
        directory.resolve("$ARTIFACT-$VERSION.pom").writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>$GROUP</groupId>
              <artifactId>$ARTIFACT</artifactId>
              <version>$VERSION</version>
            </project>
            """.trimIndent() + "\n",
        )
        return jar
    }

    private fun compileClass(): ByteArray {
        val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler()) { "A JDK compiler is required" }
        val work = Files.createDirectories(temporaryDirectory.resolve("generated-dependency"))
        val source = work.resolve("$CLASS_NAME.java")
        source.writeText(
            """
            package $PACKAGE_NAME;

            public final class $CLASS_NAME {
                private $CLASS_NAME() {}

                public static String shout(String input) {
                    return input.toUpperCase() + "!";
                }
            }
            """.trimIndent() + "\n",
        )
        val exitCode = compiler.run(null, null, null, "--release", "11", "-d", work.toString(), source.toString())
        check(exitCode == 0) { "Failed to compile the generated dependency class" }
        return Files.readAllBytes(work.resolve("${PACKAGE_NAME.replace('.', '/')}/$CLASS_NAME.class"))
    }

    private companion object {
        const val INSTALLATION_PROPERTY = "gvy.gls.test.gradle.installation"
        const val GROUP = "test.hermetic"
        const val ARTIFACT = "greeting-lib"
        const val VERSION = "1.0"
        const val PACKAGE_NAME = "test.hermetic.greeting"
        const val CLASS_NAME = "Shouter"
    }
}
