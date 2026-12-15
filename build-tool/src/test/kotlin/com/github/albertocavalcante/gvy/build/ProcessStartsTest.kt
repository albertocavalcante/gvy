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

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `refuses a batch file however its name is spelled`() {
        val programs = listOf("x.bat", "X.CMD", "\"C:\\a b\\mvn.cmd\"", "gradlew.bat.", "mvnw.cmd ")
        for (program in programs) {
            val refusal = assertFailsWith<ProcessStartRefusedException>(program) {
                ProcessStarts.start(ProcessBuilder(program, "-v"))
            }
            assertTrue(refusal.message.orEmpty().contains("batch file"), refusal.message)
        }
    }

    @Test
    fun `refuses an empty command`() {
        assertFailsWith<ProcessStartRefusedException> {
            ProcessStarts.start(ProcessBuilder(emptyList<String>()))
        }
    }

    @Test
    fun `starts an ordinary executable`() {
        val builder = ProcessBuilder(testJavaExecutable().toString(), "-version").redirectErrorStream(true)

        val process = ProcessStarts.start(builder)
        val output = process.inputStream.readAllBytes().decodeToString()

        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "java -version did not exit")
        assertEquals(0, process.exitValue(), output)
    }

    @Test
    fun `the bounded runner refuses a batch file before starting anything`() {
        val tool = tempDir.resolve("tool.cmd")
        tool.writeText("@echo off\r\necho ran> \"%~dp0tool.marker\"\r\n")

        assertFailsWith<ProcessStartRefusedException> {
            BoundedProcessRunner.run(listOf(tool.toString()), tempDir, 10.seconds)
        }
        assertFalse(tempDir.resolve("tool.marker").exists(), "the batch file ran")
    }

    @Test
    fun `only ProcessStarts starts a process in build-tool main sources`() {
        val root = mainSourceRoot()
        val sources = Files.walk(root).use { paths ->
            paths.filter { it.fileName.toString().endsWith(".kt") }.toList()
        }
        val guard = sources.single { it.fileName.toString() == "ProcessStarts.kt" }
        assertTrue(ProcessStartScan.startsProcess(guard.readText()), "the scan must recognise the guarded start")
        for (name in listOf("BoundedProcessRunner.kt", "BspClient.kt")) {
            val source = sources.single { it.fileName.toString() == name }.readText()
            assertTrue("ProcessStarts.start(" in source, "$name must start its process through ProcessStarts")
        }

        val offenders = sources
            .filter { it != guard && ProcessStartScan.startsProcess(it.readText()) }
            .map { root.relativize(it).toString() }

        assertEquals(emptyList<String>(), offenders)
    }

    @Test
    fun `the scan recognises direct process starts`() {
        val direct = listOf(
            "ProcessBuilder(command)\n    .directory(dir.toFile())\n    .redirectErrorStream(true)\n    .start()",
            "val process = ProcessBuilder(listOf(\"a\")).start()",
            "val builder = ProcessBuilder(argv).apply {\n    directory(dir)\n}\nreturn builder.start()",
            "fun launch(pb: ProcessBuilder): Process = pb.start()",
            "ProcessBuilder(cmd).let { it.start() }",
            "builders.map(ProcessBuilder::start)",
            "Runtime.getRuntime().exec(arrayOf(\"x\"))",
            "ProcessBuilder.startPipeline(builders)",
        )
        for (source in direct) {
            assertTrue(ProcessStartScan.startsProcess(source), source)
        }

        val guarded = listOf(
            "ProcessStarts.start(ProcessBuilder(command).directory(dir.toFile()))",
            "val builder = ProcessBuilder(cmd)\nProcessStarts.start(builder)",
            "val reader = Thread { }\nreader.start()\nProcessStarts.start(ProcessBuilder(cmd))",
            "// ProcessBuilder(cmd).start()\nlauncher.startListening()",
        )
        for (source in guarded) {
            assertFalse(ProcessStartScan.startsProcess(source), source)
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
 * Recognises Kotlin source that starts a process directly: a `ProcessBuilder(...)` call chain that reaches `.start(`,
 * a name declared as or assigned a `ProcessBuilder` that is given `.start(` or `::start`, `ProcessBuilder::start`,
 * `Runtime.getRuntime().exec` and `ProcessBuilder.startPipeline`. Comments are ignored. `ProcessStarts.start(...)` is
 * the guarded start, not a direct one.
 */
private object ProcessStartScan {
    private const val BUILDER_CALL = "ProcessBuilder("

    private val blockComment = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
    private val lineComment = Regex("""//[^\n]*""")
    private val directStarts = listOf(
        Regex("""\bRuntime\s*\.\s*getRuntime\s*\(\s*\)\s*\.\s*exec\b"""),
        Regex("""\bProcessBuilder\s*\.\s*startPipeline\b"""),
        Regex("""\bProcessBuilder\s*::\s*start\b"""),
    )
    private val builderNames = Regex("""\b(\w+)\s*(?::\s*ProcessBuilder\b|=\s*ProcessBuilder\s*\()""")
    private val chainLink = Regex("""\s*(?:\?|!!)?\.\s*\w+\s*[({]""")
    private val startCall = Regex("""(?<!ProcessStarts)(?:\?|!!)?\.\s*start\s*\(""")

    fun startsProcess(source: String): Boolean {
        val code = source.replace(blockComment, " ").replace(lineComment, " ")
        return directStarts.any { it.containsMatchIn(code) } || startsBuilderChain(code) || startsNamedBuilder(code)
    }

    private fun startsBuilderChain(code: String): Boolean {
        var index = code.indexOf(BUILDER_CALL)
        while (index >= 0) {
            if (startCall.containsMatchIn(builderChain(code, index))) return true
            index = code.indexOf(BUILDER_CALL, index + 1)
        }
        return false
    }

    private fun startsNamedBuilder(code: String): Boolean = builderNames.findAll(code).any { match ->
        val name = Regex.escape(match.groupValues[1])
        Regex("""\b$name\s*(?:(?:\?|!!)?\.\s*start\s*\(|::\s*start\b)""").containsMatchIn(code)
    }

    /** The call chain that begins with the `ProcessBuilder(` at [start]: its arguments and every chained call. */
    private fun builderChain(code: String, start: Int): String {
        var end = closingIndex(code, start + BUILDER_CALL.length - 1) ?: return code.substring(start)
        while (true) {
            val link = chainLink.find(code, end + 1)?.takeIf { it.range.first == end + 1 } ?: break
            end = closingIndex(code, link.range.last) ?: return code.substring(start)
        }
        return code.substring(start, end + 1)
    }

    /** The index of the bracket that closes the one at [open], or null when the source ends first. */
    private fun closingIndex(code: String, open: Int): Int? {
        val opening = code[open]
        val closing = if (opening == '(') ')' else '}'
        var depth = 0
        for (index in open until code.length) {
            if (code[index] == opening) depth++
            if (code[index] == closing) depth--
            if (depth == 0) return index
        }
        return null
    }
}
