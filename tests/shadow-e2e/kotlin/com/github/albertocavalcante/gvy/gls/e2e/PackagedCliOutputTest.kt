// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PackagedCliOutputTest {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `packaged CLI emits only the command result with or without a startup warning`(
        withWarning: Boolean,
        @TempDir workspace: Path,
    ) {
        val jar = requireNotNull(BazelRunfiles.resolve(requireNotNull(System.getProperty("groovy.lsp.e2e.execJar"))))
            .toRealPath()
        val config = if (withWarning) warningConfiguration(jar, workspace) else null
        val formatFile = Files.writeString(workspace.resolve("FormatSmoke.groovy"), "class FormatSmoke {}\n")
        val checkFile = Files.writeString(
            workspace.resolve("A.groovy"),
            "class A {\n    String greet(String name) {\n        println name\n        return name\n    }\n}\n",
        )

        val version = runJar(jar, workspace, config, "version", "--json")
        assertTrue(Json.parseToJsonElement(version).jsonObject.getValue("version").jsonPrimitive.content.isNotBlank())

        val formatted = runJar(jar, workspace, config, "format", formatFile.toString())
        assertEquals("class FormatSmoke {\n}\n", formatted.replace("\r\n", "\n"))

        val sarif = runJar(jar, workspace, config, "check", "--format", "SARIF", checkFile.toString())
        val report = Json.parseToJsonElement(sarif).jsonObject
        assertEquals("2.1.0", report.getValue("version").jsonPrimitive.content)
        assertTrue(report.getValue("runs").jsonArray.isNotEmpty())

        val indexFile = workspace.resolve("index.lsif").toAbsolutePath()
        val index = runJar(jar, workspace, config, "index", "--format", "LSIF", "--output", indexFile.toString())
        assertEquals("Successfully exported LSIF index to $indexFile\n", index.replace("\r\n", "\n"))
        assertTrue(Files.size(indexFile) > 0)
    }

    private fun warningConfiguration(jar: Path, workspace: Path): Path {
        val configuration = JarFile(jar.toFile()).use { archive ->
            val entry = assertNotNull(archive.getJarEntry("logback.xml"))
            archive.getInputStream(entry).bufferedReader().use { it.readText() }
        }
        // Deliberately trigger the same Logback status-printer path as a version-mismatch warning.
        val listenerTag = "<statusListener"
        check(configuration.contains(listenerTag))
        val withWarning = configuration.replaceFirst(
            listenerTag,
            "<$WARNING_PROPERTY>ignored</$WARNING_PROPERTY>\n$listenerTag",
        )
        return Files.writeString(workspace.resolve("smoke-logback.xml"), withWarning)
    }

    private fun runJar(jar: Path, workspace: Path, config: Path?, vararg args: String): String =
        SessionResources().use { resources ->
            val budget = CleanupBudget(TimeUnit.SECONDS.toNanos(5))
            val capture = resources.own(CliOutputCapture(1024 * 1024, cleanupBudget = budget))
            val command = buildList {
                add(resolveJavaBinary())
                add("-Xmx512m")
                config?.let { add("-Dlogback.configurationFile=$it") }
                addAll(listOf("-jar", jar.toString()))
                addAll(args)
            }
            val process = ProcessBuilder(command).directory(workspace.toFile()).apply {
                environment()["NO_COLOR"] = "1"
            }.start()
            resources.own(CliProcess(process, resources.interruption, budget))
            process.outputStream.close()
            val result = capture.await(process, 60)
            assertEquals(0, result.exitCode, "${args.first()} failed: ${result.stderr}")
            if (config != null) assertTrue(result.stderr.contains(WARNING_PROPERTY), "${args.first()}: missing warning")
            assertTrue(!result.stderr.contains("|-INFO"), "${args.first()}: routine Logback status escaped")
            result.stdout
        }

    private companion object {
        const val WARNING_PROPERTY = "gvySmokeUnknownProperty"
    }
}
