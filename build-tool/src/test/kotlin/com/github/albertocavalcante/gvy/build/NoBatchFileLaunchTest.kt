// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build

import com.github.albertocavalcante.gvy.build.maven.MavenBuildTool
import com.github.albertocavalcante.gvy.build.maven.MavenCliSystem
import com.github.albertocavalcante.gvy.build.maven.fakeMavenHome
import com.github.albertocavalcante.gvy.build.maven.pathValue
import com.github.albertocavalcante.gvy.build.maven.testJavaExecutable
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The acceptance test for "the server never starts a Windows batch file". A workspace holds `gradlew.bat` and
 * `mvnw.cmd`, and a directory first on `PATH` holds `mvn.cmd`; each writes a marker file beside itself when it runs.
 * Windows behaviour is forced, so every assertion holds on every system; on Windows a canary also proves that the
 * batch files really would leave their markers.
 */
@Timeout(120)
class NoBatchFileLaunchTest {

    private val permit = ExecutionGate.require(ExecutionAuthority.GRANTED)

    @TempDir
    lateinit var tempDir: Path

    private lateinit var workspace: Path
    private lateinit var batchDirectory: Path
    private lateinit var batchFiles: List<Path>

    @BeforeEach
    fun createBatchFiles() {
        workspace = Files.createDirectories(tempDir.resolve("workspace"))
        workspace.resolve("pom.xml").writeText(POM)
        val wrapperDirectory = Files.createDirectories(workspace.resolve(".mvn").resolve("wrapper"))
        wrapperDirectory.resolve("maven-wrapper.properties").writeText(WRAPPER_PROPERTIES)
        batchDirectory = Files.createDirectories(tempDir.resolve("batch-first"))
        batchFiles = listOf(
            markerScript(workspace.resolve("gradlew.bat")),
            markerScript(workspace.resolve("mvnw.cmd")),
            markerScript(batchDirectory.resolve("mvn.cmd")),
        )
    }

    @Test
    fun `the bounded runner refuses every batch file`() {
        for (batchFile in batchFiles) {
            assertFailsWith<ProcessStartRefusedException>(batchFile.toString()) {
                BoundedProcessRunner.run(permit, listOf(batchFile.toString(), "-v"), workspace, 30.seconds)
            }
        }

        assertNoMarkers()
    }

    @Test
    fun `without an installed Maven the Windows fallback starts nothing and says why`() {
        val commands = mutableListOf<List<String>>()
        val system = forcedWindows(windowsPath(batchDirectory), commands)

        val result = MavenBuildTool(ExecutionAuthoritySource.GRANTED).resolveViaCliWithNotices(workspace, system)

        assertTrue(result.classpath.isEmpty(), "${result.classpath}")
        assertEquals(listOf("Maven wrapper not supported on Windows yet."), result.notices)
        assertTrue(commands.isEmpty(), "nothing may be started: $commands")
        assertNoMarkers()
    }

    @Test
    fun `with an installed Maven the Windows fallback starts it directly instead of the wrapper`() {
        val home = fakeMavenHome(tempDir.resolve("maven-home"), version = "3.9.9")
        val commands = mutableListOf<List<String>>()
        val system = forcedWindows(windowsPath(batchDirectory, home.resolve("bin")), commands)

        val result = MavenBuildTool(ExecutionAuthoritySource.GRANTED).resolveViaCliWithNotices(workspace, system)

        val notice = "Maven wrapper is not run on Windows yet: using installed Maven 3.9.9 " +
            "(the wrapper requests 3.9.6)."
        assertEquals(listOf(notice), result.notices)
        val command = commands.single()
        assertEquals(testJavaExecutable().toString(), command.first())
        val classworldsJar = home.toRealPath().resolve("boot").resolve("plexus-classworlds-2.8.0.jar")
        assertEquals(classworldsJar.toString(), command[command.indexOf("-classpath") + 1])
        assertTrue(command.none { ProcessStarts.isBatchFile(it) }, "$command")
        assertNoMarkers()
    }

    @Test
    fun `the notice says when the requested wrapper version is unknown`() {
        workspace.resolve(".mvn").resolve("wrapper").resolve("maven-wrapper.properties").deleteExisting()
        val home = fakeMavenHome(tempDir.resolve("maven-home"), version = "3.9.9")
        val system = forcedWindows(windowsPath(batchDirectory, home.resolve("bin")), mutableListOf())

        val result = MavenBuildTool(ExecutionAuthoritySource.GRANTED).resolveViaCliWithNotices(workspace, system)

        val notice = "Maven wrapper is not run on Windows yet: using installed Maven 3.9.9 " +
            "(the wrapper requests an unknown version)."
        assertEquals(listOf(notice), result.notices)
        assertNoMarkers()
    }

    @Test
    fun `a malformed wrapper properties file neither fails the fallback nor names a version`() {
        val properties = workspace.resolve(".mvn").resolve("wrapper").resolve("maven-wrapper.properties")
        properties.writeText("distributionUrl=\\uZZ\n")
        val home = fakeMavenHome(tempDir.resolve("maven-home"), version = null)
        val commands = mutableListOf<List<String>>()
        val system = forcedWindows(windowsPath(batchDirectory, home.resolve("bin")), commands)

        val result = MavenBuildTool(ExecutionAuthoritySource.GRANTED).resolveViaCliWithNotices(workspace, system)

        val notice = "Maven wrapper is not run on Windows yet: using an installed Maven of unknown version " +
            "(the wrapper requests an unknown version)."
        assertEquals(listOf(notice), result.notices)
        assertEquals(1, commands.size, "the installed Maven must still be started: $commands")
        assertNoMarkers()
    }

    @Test
    fun `on Windows a workspace with only a POSIX wrapper uses the installed Maven without a notice`() {
        val posixOnly = Files.createDirectories(tempDir.resolve("posix-wrapper-only"))
        // Its own .mvn makes it the Maven base directory, whatever lies above the temporary directory.
        Files.createDirectories(posixOnly.resolve(".mvn"))
        posixOnly.resolve("pom.xml").writeText(POM)
        posixOnly.resolve("mvnw").writeText("#!/bin/sh\nexit 0\n")
        val home = fakeMavenHome(tempDir.resolve("maven-home"), version = "3.9.9")
        val commands = mutableListOf<List<String>>()
        val system = forcedWindows(windowsPath(batchDirectory, home.resolve("bin")), commands)

        val result = MavenBuildTool(ExecutionAuthoritySource.GRANTED).resolveViaCliWithNotices(posixOnly, system)

        assertEquals(emptyList(), result.notices)
        assertEquals(testJavaExecutable().toString(), commands.single().first())
        assertNoMarkers()
    }

    @Test
    fun `on Windows the batch files are live, so their absent markers are meaningful`() {
        assumeTrue(BuildExecutableResolver.isWindows, "only Windows runs batch files")
        val canary = batchFiles.first()

        // The test itself may start cmd.exe; only the server's code must never start a batch file.
        val process = ProcessBuilder("cmd.exe", "/c", canary.toString()).redirectErrorStream(true).start()
        process.inputStream.readAllBytes()

        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "cmd.exe did not exit")
        assertTrue(markerOf(canary).exists(), "the canary batch file did not write its marker")
    }

    /** Windows behaviour on any system: each command is recorded, then run for real through [BoundedProcessRunner]. */
    private fun forcedWindows(pathValue: String, commands: MutableList<List<String>>): MavenCliSystem = MavenCliSystem(
        windows = true,
        pathValue = pathValue,
        environment = emptyMap(),
        runCommand = { command, directory ->
            commands.add(command)
            BoundedProcessRunner.run(permit, command, directory, 60.seconds)
        },
    )

    private fun windowsPath(vararg directories: Path): String = pathValue(true, *directories)

    /** A batch file that writes `<its name>.marker` beside itself when it runs. */
    private fun markerScript(path: Path): Path {
        path.writeText("@echo off\r\necho ran> \"%~dp0${path.fileName}.marker\"\r\n")
        return path
    }

    private fun markerOf(script: Path): Path = script.resolveSibling("${script.fileName}.marker")

    private fun assertNoMarkers() {
        for (batchFile in batchFiles) {
            assertFalse(markerOf(batchFile).exists(), "$batchFile ran")
        }
    }

    private companion object {
        const val POM = "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion>" +
            "<groupId>com.example</groupId><artifactId>no-batch-launch</artifactId><version>1.0.0</version></project>\n"
        const val WRAPPER_PROPERTIES = "distributionUrl=https\\://repo.maven.apache.org/maven2/org/apache/maven/" +
            "apache-maven/3.9.6/apache-maven-3.9.6-bin.zip\n"
    }
}
