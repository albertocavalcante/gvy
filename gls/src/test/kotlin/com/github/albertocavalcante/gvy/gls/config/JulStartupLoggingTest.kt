// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.config

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.logging.ConsoleHandler
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import com.github.albertocavalcante.gvy.gls.main as glsMain

class JulStartupLoggingTest {
    @Test
    fun `server startup routes localized JUL records through configured Logback stderr`(@TempDir directory: Path) {
        // Run in its own JVM because JUL handlers, locale and the CLI's shutdown hooks are process-wide.
        val classpath = runtimeClasspath()
        val argsFile = directory.resolve("java.args")
        val escapedClasspath = classpath.replace("\\", "\\\\").replace("\"", "\\\"")
        Files.writeString(
            argsFile,
            listOf(
                "-Xmx256m",
                "-Duser.language=de",
                "-Duser.country=DE",
                "-cp",
                "\"$escapedClasspath\"",
                JulStartupLoggingProbe::class.java.name,
            ).joinToString("\n"),
        )
        val javaBin = Path.of(System.getProperty("java.home"), "bin")
        val executable = javaBin.resolve("java").takeIf { Files.isRegularFile(it) } ?: javaBin.resolve("java.exe")
        val stdout = directory.resolve("stdout.txt")
        val stderr = directory.resolve("stderr.txt")
        val process = ProcessBuilder(executable.toString(), "@$argsFile")
            .redirectOutput(stdout.toFile())
            .redirectError(stderr.toFile())
            .start()
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "JUL startup probe did not finish")
            val errors = Files.readString(stderr)
            assertEquals(0, process.exitValue(), errors)
            val records = errors.lineSequence().filter { "JUL_STARTUP_" in it }.toList()
            assertEquals(2, records.size, "INFO must be suppressed and WARN/ERROR emitted once each: $records")
            val prefix = Regex("""^\d{2}:\d{2}:\d{2}\.\d{3} \[[^]]+] """)
            assertTrue(records.all { prefix.containsMatchIn(it) }, "Expected single-line Logback records: $records")
            assertTrue(
                records[0].contains(" WARN  org.eclipse.lsp4j.julStartupTest -- JUL_STARTUP_WARNING"),
                records[0],
            )
            assertTrue(records[1].contains(" ERROR org.eclipse.lsp4j.julStartupTest -- JUL_STARTUP_ERROR"), records[1])
            val output = Files.readString(stdout)
            assertTrue(output.contains("\"version\""), "CLI should still return its version JSON")
            assertFalse(output.contains("JUL_STARTUP_"), "Log records must never pollute stdout")
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor(5, TimeUnit.SECONDS)
            }
        }
    }

    // Gradle's worker can keep the actual test classpath in URL class loaders instead of java.class.path.
    private fun runtimeClasspath(): String = generateSequence(javaClass.classLoader) { it.parent }
        .filterIsInstance<URLClassLoader>()
        .flatMap { it.getURLs().asSequence() }
        .filter { it.protocol == "file" }
        .map { Path.of(it.toURI()).toString() }
        .plus(System.getProperty("java.class.path").split(File.pathSeparator).asSequence())
        .distinct()
        .joinToString(File.pathSeparator)
}

/** Child-process fixture exercising real GLS startup without mutating logging in the JUnit worker. */
internal object JulStartupLoggingProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        check(Locale.getDefault().language == "de")
        val root = Logger.getLogger("")
        root.handlers.forEach(root::removeHandler)
        root.addHandler(ConsoleHandler().apply { level = Level.ALL })
        root.level = Level.ALL
        val logger = Logger.getLogger("org.eclipse.lsp4j.julStartupTest").apply { level = Level.ALL }

        glsMain(arrayOf("version", "--json"))
        logger.info("JUL_STARTUP_INFO")
        logger.warning("JUL_STARTUP_WARNING")
        logger.severe("JUL_STARTUP_ERROR")
    }
}
