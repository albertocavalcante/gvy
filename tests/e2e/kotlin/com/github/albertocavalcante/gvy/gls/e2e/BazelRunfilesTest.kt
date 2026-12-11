// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.TimeUnit

class BazelRunfilesTest {
    @TempDir
    lateinit var directory: Path

    private val workingDirectory: Path
        get() = directory.toRealPath()

    @Test
    fun `local lookup accepts existing files and directories`() {
        val file = fixture("artifact.jar")
        val folder = Files.createDirectories(workingDirectory.resolve("assets"))

        for (expected in listOf(file, folder)) {
            val result = probe(expected.fileName.toString())

            assertEquals("false", result.getProperty("bazel"))
            assertEquals(expected.toString(), result.getProperty("resolved"))
            assertEquals(expected.toString(), result.getProperty("subprocess"))
            assertEquals(expected.toString(), result.getProperty("required"))
            assertEquals(expected.toString(), result.getProperty("defaultRequired"))
        }
    }

    @Test
    fun `missing local lookup returns null but keeps the subprocess candidate and error context`() {
        val input = "missing.jar"
        val expected = workingDirectory.resolve(input)
        val result = probe(input)

        assertNull(result.getProperty("resolved"))
        assertEquals(expected.toString(), result.getProperty("subprocess"))
        assertEquals(
            "Unable to locate test executable at path: $input\n" +
                "  Working directory: $workingDirectory\n  Resolved path: $expected",
            result.getProperty("required.error"),
        )
        assertEquals(
            "Unable to locate $input at path: $input\n" +
                "  Working directory: $workingDirectory\n  Resolved path: $expected",
            result.getProperty("defaultRequired.error"),
        )
    }

    @Test
    fun `RUNFILES_DIR wins over TEST_SRCDIR and the local working directory`() {
        fixture("artifact.jar")
        fixture("secondary/custom/artifact.jar")
        val expected = fixture("primary/custom/artifact.jar")

        val result = probe(
            "artifact.jar",
            mapOf(
                "RUNFILES_DIR" to workingDirectory.resolve("primary").toString(),
                "TEST_SRCDIR" to workingDirectory.resolve("secondary").toString(),
                "TEST_WORKSPACE" to "custom",
            ),
        )

        assertEquals("true", result.getProperty("bazel"))
        assertEquals(expected.toString(), result.getProperty("resolved"))
        assertEquals(expected.toString(), result.getProperty("required"))
    }

    @Test
    fun `TEST_SRCDIR supplies runfiles with the default workspace when RUNFILES_DIR is absent`() {
        val expected = fixture("runfiles/_main/artifact.jar")

        val result = probe("artifact.jar", mapOf("TEST_SRCDIR" to workingDirectory.resolve("runfiles").toString()))

        assertEquals("true", result.getProperty("bazel"))
        assertEquals(expected.toString(), result.getProperty("resolved"))
        assertEquals(expected.toString(), result.getProperty("subprocess"))
    }

    @Test
    fun `a missing Bazel candidate never falls back to TEST_SRCDIR or the working directory`() {
        fixture("artifact.jar")
        fixture("secondary/custom/artifact.jar")
        val runfiles = workingDirectory.resolve("missing-runfiles")
        val expected = runfiles.resolve("custom/artifact.jar")

        val result = probe(
            "artifact.jar",
            mapOf(
                "RUNFILES_DIR" to runfiles.toString(),
                "TEST_SRCDIR" to workingDirectory.resolve("secondary").toString(),
                "TEST_WORKSPACE" to "custom",
            ),
        )

        assertEquals("true", result.getProperty("bazel"))
        assertNull(result.getProperty("resolved"))
        assertEquals(expected.toString(), result.getProperty("subprocess"))
        assertEquals(
            "Unable to locate test executable at path: artifact.jar\n" +
                "  Bazel runfiles dir: $runfiles\n  Workspace name: custom\n  Resolved path: $expected",
            result.getProperty("required.error"),
        )
    }

    @Test
    fun `an empty RUNFILES_DIR remains present and overrides TEST_SRCDIR`() {
        fixture("_main/artifact.jar")
        fixture("secondary/_main/artifact.jar")

        val result = probe(
            "artifact.jar",
            mapOf("RUNFILES_DIR" to "", "TEST_SRCDIR" to workingDirectory.resolve("secondary").toString()),
        )

        assertEquals("true", result.getProperty("bazel"))
        val expected = Path.of("_main", "artifact.jar").toString()
        assertEquals(expected, result.getProperty("resolved"))
        assertEquals(expected, result.getProperty("subprocess"))
    }

    @Test
    fun `an empty TEST_SRCDIR still activates Bazel lookup`() {
        fixture("_main/artifact.jar")

        val result = probe("artifact.jar", mapOf("TEST_SRCDIR" to ""))

        assertEquals("true", result.getProperty("bazel"))
        assertEquals(Path.of("_main", "artifact.jar").toString(), result.getProperty("resolved"))
    }

    @Test
    fun `an empty workspace name is retained instead of defaulting to main`() {
        val expected = fixture("runfiles/artifact.jar")
        fixture("runfiles/_main/artifact.jar")

        val result = probe(
            "artifact.jar",
            mapOf("RUNFILES_DIR" to workingDirectory.resolve("runfiles").toString(), "TEST_WORKSPACE" to ""),
        )

        assertEquals(expected.toString(), result.getProperty("resolved"))
        assertEquals(expected.toString(), result.getProperty("subprocess"))
    }

    @Test
    fun `a relative runfiles directory produces a relative candidate`() {
        fixture("runfiles/custom/artifact.jar")

        val result = probe("artifact.jar", mapOf("RUNFILES_DIR" to "runfiles", "TEST_WORKSPACE" to "custom"))

        val expected = Path.of("runfiles", "custom", "artifact.jar").toString()
        assertEquals(expected, result.getProperty("resolved"))
        assertEquals(expected, result.getProperty("subprocess"))
        assertFalse(Path.of(result.getProperty("subprocess")).isAbsolute)
    }

    @Test
    fun `absolute input bypasses the local and Bazel prefixes`() {
        val expected = fixture("absolute/artifact.jar")

        for (environment in listOf(emptyMap<String, String>(), mapOf("RUNFILES_DIR" to "missing-runfiles"))) {
            val result = probe(expected.toString(), environment)

            assertEquals(expected.toString(), result.getProperty("resolved"))
            assertEquals(expected.toString(), result.getProperty("subprocess"))
            assertEquals(expected.toString(), result.getProperty("required"))
        }
    }

    @Test
    fun `local candidate spelling retains parent segments`() {
        fixture("artifact.jar")
        Files.createDirectories(workingDirectory.resolve("nested"))
        val input = "nested/../artifact.jar"

        val result = probe(input)

        val expected = workingDirectory.resolve(input).toString()
        assertEquals(expected, result.getProperty("resolved"))
        assertEquals(expected, result.getProperty("subprocess"))
    }

    @Test
    fun `a workspace name alone does not activate Bazel lookup`() {
        val expected = fixture("artifact.jar")

        val result = probe("artifact.jar", mapOf("TEST_WORKSPACE" to "unused"))

        assertEquals("false", result.getProperty("bazel"))
        assertEquals(expected.toString(), result.getProperty("resolved"))
    }

    private fun fixture(relativePath: String): Path = workingDirectory.resolve(relativePath).also { path ->
        Files.createDirectories(checkNotNull(path.parent))
        Files.writeString(path, "fixture")
    }

    private fun probe(input: String, environment: Map<String, String> = emptyMap()): Properties {
        val outputDirectory = Files.createTempDirectory(workingDirectory, "probe-")
        val resultFile = outputDirectory.resolve("result.properties")
        val logFile = outputDirectory.resolve("process.log")
        val javaName = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        val java = Path.of(System.getProperty("java.home"), "bin", javaName)
        val builder = ProcessBuilder(
            java.toString(),
            "-Xmx32m",
            "-cp",
            probeClasspath(),
            BazelRunfilesProbe::class.java.name,
            input,
            "test executable",
            resultFile.toString(),
        ).directory(workingDirectory.toFile()).redirectErrorStream(true).redirectOutput(logFile.toFile())
        builder.environment().apply {
            listOf("RUNFILES_DIR", "TEST_SRCDIR", "TEST_WORKSPACE").forEach { remove(it) }
            putAll(environment)
        }
        val process = builder.start()
        try {
            assertTrue(process.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS), "Runfiles probe timed out")
            assertEquals(0, process.exitValue(), Files.readString(logFile))
            return Properties().apply { Files.newInputStream(resultFile).use { load(it) } }
        } finally {
            process.destroyForcibly()
            assertTrue(process.waitFor(PROCESS_STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS), "Runfiles probe did not exit")
        }
    }

    private fun probeClasspath(): String =
        listOf(BazelRunfiles::class.java, BazelRunfilesProbe::class.java, Unit::class.java)
            .map { type ->
                Path.of(checkNotNull(type.protectionDomain.codeSource).location.toURI()).toAbsolutePath().toString()
            }.distinct().joinToString(File.pathSeparator)

    private companion object {
        const val PROCESS_TIMEOUT_SECONDS = 15L
        const val PROCESS_STOP_TIMEOUT_SECONDS = 5L
    }
}

/** Runs the unchanged public facade in a fresh JVM, isolated from the parent test's cached environment. */
object BazelRunfilesProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val (input, description, resultFile) = args.toList()
        val result = Properties()
        result.setProperty("bazel", BazelRunfiles.isRunningUnderBazel.toString())
        BazelRunfiles.resolve(input)?.let { result.setProperty("resolved", it.toString()) }
        result.setProperty("subprocess", BazelRunfiles.resolveForSubprocess(input))
        result.capture("required") { BazelRunfiles.resolveOrThrow(input, description) }
        result.capture("defaultRequired") { BazelRunfiles.resolveOrThrow(input) }
        Files.newOutputStream(Path.of(resultFile)).use { result.store(it, null) }
    }

    private fun Properties.capture(key: String, resolve: () -> Path) {
        try {
            setProperty(key, resolve().toString())
        } catch (error: IllegalStateException) {
            setProperty("$key.error", error.message.orEmpty())
        }
    }
}

class RunfilesResolverTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `Bazel detection and subprocess resolution never consult existence`() {
        val checked = mutableListOf<Path>()
        val resolver = RunfilesResolver(
            mapOf("RUNFILES_DIR" to "runfiles", "TEST_WORKSPACE" to "workspace"),
            directory,
        ) { path -> checked.add(path) }

        assertTrue(resolver.isRunningUnderBazel)
        assertEquals(
            Path.of("runfiles", "workspace", "missing.jar").toString(),
            resolver.resolveForSubprocess("missing.jar"),
        )
        assertTrue(checked.isEmpty())
    }

    @Test
    fun `checked resolution uses one existence observation per call`() {
        val checked = mutableListOf<Path>()
        var available = false
        val candidate = directory.resolve("artifact.jar")
        val resolver = RunfilesResolver(emptyMap<String, String>(), directory) { path ->
            checked.add(path)
            available
        }

        assertNull(resolver.resolve("artifact.jar"))
        available = true
        assertEquals(candidate, resolver.resolve("artifact.jar"))
        assertEquals(candidate, resolver.resolveOrThrow("artifact.jar"))
        assertEquals(listOf(candidate, candidate, candidate), checked)
    }

    @Test
    fun `missing primary runfiles never probe a secondary root or local candidate`() {
        val primary = directory.resolve("primary")
        val secondary = directory.resolve("secondary")
        val candidate = primary.resolve("_main/artifact.jar")
        val alternatives = setOf(secondary.resolve("_main/artifact.jar"), directory.resolve("artifact.jar"))
        val checked = mutableListOf<Path>()
        val resolver = RunfilesResolver(
            mapOf("RUNFILES_DIR" to primary.toString(), "TEST_SRCDIR" to secondary.toString()),
            directory,
        ) { path ->
            checked.add(path)
            path in alternatives
        }

        assertNull(resolver.resolve("artifact.jar"))
        assertEquals(listOf(candidate), checked)
    }

    @Test
    fun `a required missing path reports its single existence observation`() {
        val root = directory.resolve("runfiles")
        val input = "nested/../missing.jar"
        val candidate = root.resolve("workspace").resolve(input)
        val checked = mutableListOf<Path>()
        val resolver = RunfilesResolver(
            mapOf("RUNFILES_DIR" to root.toString(), "TEST_WORKSPACE" to "workspace"),
            directory,
        ) { path ->
            checked.add(path)
            false
        }

        val error = assertThrows(IllegalStateException::class.java) { resolver.resolveOrThrow(input) }

        assertEquals(listOf(candidate), checked)
        assertEquals(
            "Unable to locate $input at path: $input\n" +
                "  Bazel runfiles dir: $root\n  Workspace name: workspace\n  Resolved path: $candidate",
            error.message,
        )
    }

    @Test
    fun `construction captures configured environment values before the first lookup`() {
        val environment = mutableMapOf("RUNFILES_DIR" to "original", "TEST_WORKSPACE" to "workspace")
        val resolver = RunfilesResolver(environment, directory) { true }

        environment.clear()
        environment["TEST_SRCDIR"] = "replacement"
        environment["TEST_WORKSPACE"] = "changed"

        assertTrue(resolver.isRunningUnderBazel)
        assertEquals(Path.of("original", "workspace", "artifact.jar"), resolver.resolve("artifact.jar"))
    }

    @Test
    fun `construction captures the absence of runfiles before the first lookup`() {
        val environment = mutableMapOf<String, String>()
        val resolver = RunfilesResolver(environment, directory) { true }

        environment["RUNFILES_DIR"] = "added-later"
        environment["TEST_WORKSPACE"] = "added-workspace"

        assertFalse(resolver.isRunningUnderBazel)
        assertEquals(directory.resolve("artifact.jar"), resolver.resolve("artifact.jar"))
    }

    @Test
    fun `local calculation uses the captured directory and retains absolute and parent paths`() {
        val capturedDirectory = directory.resolve("captured")
        val checked = mutableListOf<Path>()
        val resolver = RunfilesResolver(emptyMap<String, String>(), capturedDirectory) { path -> checked.add(path) }
        val relative = "nested/../artifact.jar"
        val absolute = directory.resolve("outside.jar")

        assertFalse(resolver.isRunningUnderBazel)
        assertEquals(capturedDirectory.resolve(relative).toString(), resolver.resolveForSubprocess(relative))
        assertEquals(absolute.toString(), resolver.resolveForSubprocess(absolute.toString()))
        assertTrue(checked.isEmpty())
    }

    @Test
    fun `empty environment values preserve default workspace and relative candidate spelling`() {
        val input = "nested/../artifact.jar"
        val cases = listOf(
            mapOf("TEST_SRCDIR" to "") to Path.of("_main").resolve(input),
            mapOf("RUNFILES_DIR" to "", "TEST_SRCDIR" to "unused") to Path.of("_main").resolve(input),
            mapOf("RUNFILES_DIR" to "relative", "TEST_WORKSPACE" to "") to Path.of("relative").resolve(input),
        )

        for ((environment, candidate) in cases) {
            val checked = mutableListOf<Path>()
            val resolver = RunfilesResolver(environment, directory) { path -> checked.add(path) }

            assertTrue(resolver.isRunningUnderBazel)
            assertEquals(candidate.toString(), resolver.resolveForSubprocess(input))
            assertTrue(checked.isEmpty())
        }
    }
}
