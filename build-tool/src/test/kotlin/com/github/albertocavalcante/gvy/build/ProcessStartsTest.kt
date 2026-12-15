// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build

import com.github.albertocavalcante.gvy.build.maven.testJavaExecutable
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

// Every test either is refused before anything runs or starts the test JVM's own java, which exits at once.
@Timeout(60)
class ProcessStartsTest {

    private val permit = ExecutionGate.require(ExecutionAuthority.GRANTED)

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `refuses a batch file however its name is spelled`() {
        val programs = listOf("x.bat", "X.CMD", "\"C:\\a b\\mvn.cmd\"", "gradlew.bat.", "mvnw.cmd ")
        for (program in programs) {
            val refusal = assertFailsWith<ProcessStartRefusedException>(program) {
                ProcessStarts.start(permit, listOf(program, "-v"))
            }
            assertTrue(refusal.message.orEmpty().contains("batch file"), refusal.message)
        }
    }

    @Test
    fun `refuses an empty command`() {
        assertFailsWith<ProcessStartRefusedException> { ProcessStarts.start(permit, emptyList()) }
    }

    @Test
    fun `starts an ordinary executable with its standard error kept apart by default`() {
        val process = ProcessStarts.start(permit, listOf(testJavaExecutable().toString(), "-version"))
        val output = process.inputStream.readAllBytes().decodeToString()
        val error = process.errorStream.readAllBytes().decodeToString()

        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "java -version did not exit")
        assertEquals(0, process.exitValue(), error)
        assertEquals("", output)
        assertTrue(error.contains("version"), error)
    }

    @Test
    fun `the options set the working directory and merge standard error`() {
        val command = listOf(testJavaExecutable().toString(), "-XshowSettings:properties", "-version")
        val options = ProcessStartOptions(workingDirectory = tempDir, redirectErrorStream = true)

        val process = ProcessStarts.start(permit, command, options)
        val output = process.inputStream.readAllBytes().decodeToString()

        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "java did not exit")
        assertEquals(0, process.exitValue(), output)
        val userDir = output.lines().map { it.trim() }.single { it.startsWith("user.dir = ") }
        // The last segment is compared because a temporary directory can be spelled through links or short names.
        assertTrue(userDir.endsWith(tempDir.fileName.toString()), "$userDir in $tempDir")
    }

    @Test
    fun `the bounded runner refuses a batch file before starting anything`() {
        val tool = tempDir.resolve("tool.cmd")
        tool.writeText("@echo off\r\necho ran> \"%~dp0tool.marker\"\r\n")

        assertFailsWith<ProcessStartRefusedException> {
            BoundedProcessRunner.run(permit, listOf(tool.toString()), tempDir, 10.seconds)
        }
        assertFalse(tempDir.resolve("tool.marker").exists(), "the batch file ran")
    }

    @Test
    fun `only ProcessStarts creates a process in build-tool main sources`() {
        val root = mainSourceRoot()
        val sources = Files.walk(root).use { paths ->
            paths.filter { it.fileName.toString().endsWith(".kt") }.toList()
        }
        val guard = sources.single { it.fileName.toString() == "ProcessStarts.kt" }
        assertEquals(listOf("ProcessBuilder"), ProcessStartScan.forbiddenTokens(guard.readText()))
        for (name in listOf("BoundedProcessRunner.kt", "BspClient.kt")) {
            val source = sources.single { it.fileName.toString() == name }.readText()
            assertTrue("ProcessStarts.start(" in source, "$name must start its process through ProcessStarts")
        }

        val offenders = sources
            .filter { it != guard }
            .associate { root.relativize(it).toString() to ProcessStartScan.forbiddenTokens(it.readText()) }
            .filterValues { tokens -> tokens.isNotEmpty() }

        assertEquals(emptyMap(), offenders)
    }

    @Test
    fun `the scan recognises direct process starts`() {
        val direct = mapOf(
            "ProcessBuilder(command)\n    .directory(dir.toFile())\n    .start()" to listOf("ProcessBuilder"),
            "fun configure(builder: ProcessBuilder) = builder.start()" to listOf("ProcessBuilder"),
            "import java.lang.ProcessBuilder as Launcher" to listOf("ProcessBuilder"),
            "ProcessBuilder.startPipeline(builders)" to listOf("ProcessBuilder", "startPipeline"),
            "Runtime.getRuntime().exec(arrayOf(\"x\"))" to listOf(".exec("),
            "val runtime = Runtime.getRuntime()\nruntime.exec(command)" to listOf(".exec("),
        )
        for ((source, tokens) in direct) {
            assertEquals(tokens, ProcessStartScan.forbiddenTokens(source), source)
        }

        val guarded = listOf(
            "ProcessStarts.start(command, ProcessStartOptions(workingDirectory = dir))",
            "val reader = Thread { }\nreader.start()",
            "statement.exec(sql)",
            "launcher.startListening()",
        )
        for (source in guarded) {
            assertEquals(emptyList(), ProcessStartScan.forbiddenTokens(source), source)
        }
    }

    /** build-tool's main Kotlin sources, found from Gradle's module or root directory, or from Bazel's runfiles. */
    private fun mainSourceRoot(): Path {
        val runfiles = listOfNotNull(System.getenv("RUNFILES_DIR"), System.getenv("TEST_SRCDIR"))
        val candidates = listOf(Path.of("src/main/kotlin"), Path.of("build-tool/src/main/kotlin")) +
            runfiles.map { Path.of(it, "_main/build-tool/src/main/kotlin") }
        val marker = "com/github/albertocavalcante/gvy/build/ProcessStarts.kt"
        return candidates.firstOrNull { it.resolve(marker).exists() }
            ?: error("build-tool main sources not found; searched ${candidates.joinToString()}")
    }
}

/**
 * The tokens through which Kotlin source could create or start a process without [ProcessStarts]: any mention of
 * `ProcessBuilder`, `startPipeline`, and `.exec(` in a file that mentions `Runtime`. Comments count too, which keeps
 * the check simple.
 */
private object ProcessStartScan {
    fun forbiddenTokens(source: String): List<String> = buildList {
        if ("ProcessBuilder" in source) add("ProcessBuilder")
        if ("startPipeline" in source) add("startPipeline")
        if ("Runtime" in source && ".exec(" in source) add(".exec(")
    }
}
