// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.maven

import com.github.albertocavalcante.gvy.build.BuildExecutableResolver
import com.github.albertocavalcante.gvy.build.TestEnvironment
import com.github.albertocavalcante.gvy.build.TestResources
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Runs the Maven installed on this machine's `PATH` through [MavenLauncher], without its script, and is skipped when
 * none is installed. The `no-batch-launch` CI job fails unless this test ran there and passed. Maven downloads its
 * dependency plugin and one small jar, so the test needs the network. The fixture's `.mvn/jvm.config` holds two
 * options that every Maven release line accepts.
 */
class MavenLauncherIntegrationTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    fun `resolves a classpath with the installed Maven and no wrapper`() {
        assumeFalse(TestEnvironment.isRunningInBazel, "Bazel's test sandbox has neither Maven nor the network")
        val workspace = copyOfTestMavenProject()
        val home = MavenLauncher.findMavenHome(System.getenv("PATH"), workspace, BuildExecutableResolver.isWindows)
        assumeTrue(home != null, "no installed Maven on PATH")
        assertIs<MavenCliLaunch.Installed>(planMavenCli(workspace, MavenCliSystem()).launch)

        val classpath = MavenBuildTool().resolveViaCli(workspace)

        assertTrue(classpath.isNotEmpty(), "Maven $home resolved no classpath")
        assertTrue(classpath.all { Files.isRegularFile(it) && it.toString().endsWith(".jar") }, "$classpath")
        assertTrue(classpath.any { it.fileName.toString() == "jsr305-3.0.2.jar" }, "$classpath")
        // A CI step reads this line from the JUnit report to see which Maven release ran.
        val installed = checkNotNull(home)
        val version = installed.version ?: "unknown"
        val line = installed.profile.line.displayName
        println("MavenLauncherIntegrationTest used Maven $version ($line) at ${installed.directory}")
    }

    /** The shared fixture with one small dependency added, copied so Maven's output stays out of the source tree. */
    private fun copyOfTestMavenProject(): Path {
        val workspace = Files.createDirectories(tempDir.resolve("test-maven-project"))
        // Its own .mvn makes it the Maven base directory, whatever lies above the temporary directory.
        val mvnDirectory = Files.createDirectories(workspace.resolve(".mvn"))
        // Two lines that every release line accepts, so that the launcher's jvm.config handling runs for real.
        mvnDirectory.resolve("jvm.config").writeText("-Xmx256m\n-Dgvy.fixture.marker=1\n")
        val pom = TestResources.getTestMavenProject().resolve("pom.xml").readText()
        workspace.resolve("pom.xml").writeText(pom.replace("</project>", DEPENDENCY + "</project>"))
        assertFalse(workspace.resolve("mvnw").exists() || workspace.resolve("mvnw.cmd").exists())
        return workspace
    }

    private companion object {
        const val DEPENDENCY = "  <dependencies>\n    <dependency>\n" +
            "      <groupId>com.google.code.findbugs</groupId>\n      <artifactId>jsr305</artifactId>\n" +
            "      <version>3.0.2</version>\n    </dependency>\n  </dependencies>\n"
    }
}
