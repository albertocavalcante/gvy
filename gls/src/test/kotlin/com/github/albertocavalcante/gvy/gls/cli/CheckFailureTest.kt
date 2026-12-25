// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.cli

import com.github.ajalt.clikt.core.BadParameterValue
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.parse
import com.github.albertocavalcante.gvy.build.ResolutionStatus
import com.github.albertocavalcante.gvy.diagnostics.api.DiagnosticConfiguration
import com.github.albertocavalcante.gvy.diagnostics.api.WorkspaceContext
import com.github.albertocavalcante.gvy.diagnostics.codenarc.CodeAnalyzer
import com.github.albertocavalcante.gvy.diagnostics.codenarc.CodeNarcDiagnosticProvider
import com.github.albertocavalcante.gvy.diagnostics.codenarc.RulesetConfiguration
import com.github.albertocavalcante.gvy.diagnostics.codenarc.RulesetResolver
import com.github.albertocavalcante.gvy.gls.providers.diagnostics.DiagnosticProviderAdapter
import com.github.albertocavalcante.gvy.gls.services.DiagnosticProviderFailure
import com.github.albertocavalcante.gvy.gls.services.DiagnosticsCollectionResult
import com.github.albertocavalcante.gvy.gls.services.DiagnosticsService
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.codenarc.results.Results
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CheckFailureTest {
    @Test
    fun `analysis failure fails mixed checks and identifies the failed file`(@TempDir dir: File) {
        val good = File(dir, "good.groovy").apply { writeText("class Good {}") }
        val bad = File(dir, "bad.groovy").apply { writeText("class Bad {}") }
        val command = GlsCommand(
            FormatCommand(),
            CheckCommand(analyze = { file, _ ->
                if (file == bad) throw IOException("analysis unavailable")
                DiagnosticsCollectionResult(emptyList(), emptyList(), emptyList())
            }),
        )
        val output = ByteArrayOutputStream()
        val previous = System.out
        System.setOut(PrintStream(output))
        try {
            val result = assertFailsWith<ProgramResult> {
                command.parse(listOf("--no-color", "check", good.path, bad.path))
            }
            assertEquals(1, result.statusCode)
        } finally {
            System.setOut(previous)
        }
        val text = output.toString()
        assertTrue(text.contains("OK: ${good.path}"), text)
        assertTrue(text.contains(bad.path) && text.contains("analysis unavailable"), text)
        assertFalse(text.contains("OK: ${bad.path}"), text)
    }

    @Test
    fun `file read failure fails the command`(@TempDir dir: File) {
        val file = File(dir, "gone.groovy").apply { writeText("class Gone {}") }
        val command = GlsCommand(
            FormatCommand(),
            CheckCommand(analyze = { requested, _ ->
                requested.delete()
                requested.readText()
                DiagnosticsCollectionResult(emptyList(), emptyList(), emptyList())
            }),
        )
        val result = assertFailsWith<ProgramResult> { command.parse(listOf("check", file.path)) }
        assertEquals(1, result.statusCode)
    }

    @Test
    fun `sarif describes the target version codes`(@TempDir dir: File) {
        val file = File(dir, "Jenkinsfile").apply { writeText("") }
        val output = File(dir, "version.sarif")
        val diagnostic = Diagnostic(Range(Position(0, 0), Position(0, 1)), "Groovy 3.0 or later is needed").apply {
            severity = DiagnosticSeverity.Error
            setCode("groovy-version")
        }
        val command = GlsCommand(
            FormatCommand(),
            CheckCommand(analyze = { _, _ ->
                DiagnosticsCollectionResult(listOf(diagnostic), emptyList(), emptyList())
            }),
        )

        assertFailsWith<ProgramResult> {
            command.parse(listOf("check", "--format", "sarif", "--output", output.path, file.path))
        }

        val run = Json.parseToJsonElement(output.readText()).jsonObject.getValue("runs").jsonArray.single().jsonObject
        val rules = run.getValue("tool").jsonObject.getValue("driver").jsonObject.getValue("rules").jsonArray
        val ids = rules.map { it.jsonObject.getValue("id").jsonPrimitive.content }
        assertTrue("groovy-version" in ids && "groovy-version-meaning" in ids, ids.toString())
        val result = run.getValue("results").jsonArray.single().jsonObject
        assertEquals("groovy-version", result.getValue("ruleId").jsonPrimitive.content)
    }

    @Test
    fun `sarif marks failed analysis unsuccessful`(@TempDir dir: File) {
        val file = File(dir, "bad.groovy").apply { writeText("") }
        val outputFile = File(dir, "result.sarif")
        val command =
            GlsCommand(FormatCommand(), CheckCommand(analyze = { _, _ -> throw IOException("analysis unavailable") }))
        val result = assertFailsWith<ProgramResult> {
            command.parse(listOf("check", "--format", "sarif", "--output", outputFile.path, file.path))
        }
        assertEquals(1, result.statusCode)
        assertTrue(outputFile.readText().contains("\"executionSuccessful\": false"))
    }

    @Test
    fun `sarif accounts for each clean and incomplete file`(@TempDir dir: File) {
        val clean = File(dir, "clean file.groovy").apply { writeText("") }
        val failed = File(dir, "failed.groovy").apply { writeText("") }
        val output = File(dir, "results.sarif")
        val command = GlsCommand(
            FormatCommand(),
            CheckCommand(analyze = { file, _ ->
                if (file == failed) throw IOException("unavailable")
                DiagnosticsCollectionResult(emptyList(), emptyList(), emptyList())
            }),
        )
        assertFailsWith<ProgramResult> {
            command.parse(listOf("check", "--format", "sarif", "--output", output.path, clean.path, failed.path))
        }
        val run = Json.parseToJsonElement(output.readText()).jsonObject.getValue("runs").jsonArray.single().jsonObject
        val checks = run.getValue("properties").jsonObject.getValue("gvyFileChecks").jsonArray.map { entry ->
            val record = entry.jsonObject
            Triple(
                record.getValue("uri").jsonPrimitive.content,
                record.getValue("status").jsonPrimitive.content,
                record.getValue("failureIds").jsonArray.map { it.jsonPrimitive.content },
            )
        }
        assertEquals(
            listOf(
                Triple(clean.toURI().toASCIIString(), "complete", emptyList()),
                Triple(failed.toURI().toASCIIString(), "incomplete", listOf("analysis")),
            ),
            checks,
        )
        assertTrue(run.getValue("results").jsonArray.isEmpty())
    }

    @Test
    fun `a file whose analysis was skipped is incomplete even with no diagnostic`(@TempDir dir: File) {
        val file = File(dir, "deep.groovy").apply { writeText("class Deep {}") }
        val output = File(dir, "results.sarif")
        val command = GlsCommand(
            FormatCommand(),
            // What the service returns for a too-deep file when parser diagnostics are disabled.
            CheckCommand(analyze = { _, _ ->
                DiagnosticsCollectionResult(
                    emptyList(),
                    listOf("codenarc"),
                    emptyList(),
                    skippedProviderIds = listOf("codenarc"),
                    analysisSkippedReason = "nested deeper than 100 levels",
                )
            }),
        )

        val result = assertFailsWith<ProgramResult> {
            command.parse(listOf("check", "--format", "sarif", "--output", output.path, file.path))
        }

        assertEquals(1, result.statusCode)
        val run = Json.parseToJsonElement(output.readText()).jsonObject.getValue("runs").jsonArray.single().jsonObject
        val check = run.getValue("properties").jsonObject.getValue("gvyFileChecks").jsonArray.single().jsonObject
        assertEquals("incomplete", check.getValue("status").jsonPrimitive.content)
        assertEquals(listOf("analysis"), check.getValue("failureIds").jsonArray.map { it.jsonPrimitive.content })
        assertTrue(output.readText().contains("codenarc"), "the notification names the providers not run")
    }

    @Test
    fun `a CodeNarc stack overflow fails the check of a file that otherwise compiles`(@TempDir dir: File) {
        val file = File(dir, "Fine.groovy").apply { writeText("class Fine {}") }
        val output = File(dir, "results.sarif")
        val provider = CodeNarcDiagnosticProvider(
            workspace,
            rulesetResolver = object : RulesetResolver {
                override fun resolve(context: WorkspaceContext) =
                    RulesetConfiguration("ruleset { TrailingWhitespace }", source = "test")
            },
            codeAnalyzer = object : CodeAnalyzer {
                override fun analyze(
                    sourceCode: String,
                    fileName: String,
                    rulesetContent: String,
                    propertiesFile: String?,
                ): Results = throw StackOverflowError()
            },
        )
        val service = DiagnosticsService(listOf(DiagnosticProviderAdapter(provider, "codenarc")))
        val command = GlsCommand(
            FormatCommand(),
            CheckCommand(analyze = { requested, _ ->
                service.collectDiagnostics(requested.toURI(), requested.readText())
            }),
        )

        val result = assertFailsWith<ProgramResult> {
            command.parse(listOf("check", "--format", "sarif", "--output", output.path, file.path))
        }

        assertEquals(1, result.statusCode)
        val run = Json.parseToJsonElement(output.readText()).jsonObject.getValue("runs").jsonArray.single().jsonObject
        val check = run.getValue("properties").jsonObject.getValue("gvyFileChecks").jsonArray.single().jsonObject
        assertEquals("incomplete", check.getValue("status").jsonPrimitive.content)
        assertEquals(
            listOf("provider:codenarc"),
            check.getValue("failureIds").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    private val workspace = object : WorkspaceContext {
        override val root: Path? = null
        override fun getConfiguration() = object : DiagnosticConfiguration {
            override val isEnabled = true
            override val propertiesFile: String? = null
            override val autoDetectConfig = false
        }
    }

    @Test
    fun `sarif records a clean file when there are no findings`(@TempDir dir: File) {
        val file = File(dir, "clean file.groovy").apply { writeText("") }
        val output = File(dir, "clean.sarif")
        val command = GlsCommand(
            FormatCommand(),
            CheckCommand(analyze = { _, _ ->
                DiagnosticsCollectionResult(emptyList(), emptyList(), emptyList())
            }),
        )
        command.parse(listOf("check", "--format", "sarif", "--output", output.path, file.path))
        val run = Json.parseToJsonElement(output.readText()).jsonObject.getValue("runs").jsonArray.single().jsonObject
        val check = run.getValue("properties").jsonObject.getValue("gvyFileChecks").jsonArray.single().jsonObject
        assertEquals(file.toURI().toASCIIString(), check.getValue("uri").jsonPrimitive.content)
        assertEquals("complete", check.getValue("status").jsonPrimitive.content)
        assertTrue(check.getValue("failureIds").jsonArray.isEmpty())
        assertTrue(run.getValue("results").jsonArray.isEmpty())
    }

    @Test
    fun `provider failure retains partial diagnostics and fails sarif`(@TempDir dir: File) {
        val file = File(dir, "partial.groovy").apply { writeText("") }
        val outputFile = File(dir, "partial.sarif")
        val diagnostic = org.eclipse.lsp4j.Diagnostic(
            org.eclipse.lsp4j.Range(org.eclipse.lsp4j.Position(0, 0), org.eclipse.lsp4j.Position(0, 1)),
            "partial warning",
        )
        val command = GlsCommand(
            FormatCommand(),
            CheckCommand(analyze = { _, _ ->
                DiagnosticsCollectionResult(
                    listOf(diagnostic),
                    listOf("broken"),
                    listOf(DiagnosticProviderFailure("broken", "IOException", "offline")),
                )
            }),
        )
        assertFailsWith<ProgramResult> {
            command.parse(listOf("check", "--format", "sarif", "--output", outputFile.path, file.path))
        }
        val json = outputFile.readText()
        assertTrue(json.contains("partial warning"), json)
        assertTrue(json.contains("executionSuccessful\": false"), json)
        assertTrue(json.contains("provider:broken") && json.contains("offline") && json.contains(file.name), json)
    }

    @Test
    fun `later errors make the command fail after many warnings`(@TempDir dir: File) {
        val file = File(dir, "many.groovy").apply { writeText("") }
        val range = org.eclipse.lsp4j.Range(org.eclipse.lsp4j.Position(0, 0), org.eclipse.lsp4j.Position(0, 1))
        val warning = org.eclipse.lsp4j.Diagnostic(range, "warning").apply {
            severity = org.eclipse.lsp4j.DiagnosticSeverity.Warning
        }
        val error = org.eclipse.lsp4j.Diagnostic(range, "late error").apply {
            severity = org.eclipse.lsp4j.DiagnosticSeverity.Error
        }
        val command = GlsCommand(
            FormatCommand(),
            CheckCommand(analyze = { _, _ ->
                DiagnosticsCollectionResult(List(101) { warning } + error, emptyList(), emptyList())
            }),
        )
        val result = assertFailsWith<ProgramResult> { command.parse(listOf("check", file.path)) }
        assertEquals(1, result.statusCode)
    }

    @Test
    fun `workspace dependency failure makes text check incomplete`(@TempDir dir: File) {
        val file = File(dir, "good.groovy").apply { writeText("class Good {}") }
        val command = GlsCommand(
            FormatCommand(),
            CheckCommand(
                analyze = { _, _ -> DiagnosticsCollectionResult(emptyList(), emptyList(), emptyList()) },
                dependencyStatus = { _, _ -> null },
            ),
        )
        val output = ByteArrayOutputStream()
        val previous = System.out
        System.setOut(PrintStream(output))
        try {
            val failure = assertFailsWith<ProgramResult> {
                command.parse(listOf("--no-color", "check", "--workspace", dir.path, file.path))
            }
            assertEquals(1, failure.statusCode)
        } finally {
            System.setOut(previous)
        }
        assertTrue(output.toString().contains("Workspace dependency resolution failed"))
        assertFalse(output.toString().contains("OK: ${file.path}"))
    }

    @Test
    fun `workspace dependency failure makes sarif execution unsuccessful`(@TempDir dir: File) {
        val file = File(dir, "good.groovy").apply { writeText("class Good {}") }
        val output = File(dir, "workspace.sarif")
        val command = GlsCommand(
            FormatCommand(),
            CheckCommand(
                analyze = { _, _ -> DiagnosticsCollectionResult(emptyList(), emptyList(), emptyList()) },
                dependencyStatus = { _, _ -> null },
            ),
        )
        assertFailsWith<ProgramResult> {
            command.parse(
                listOf("check", "--workspace", dir.path, "--format", "sarif", "--output", output.path, file.path),
            )
        }
        val json = output.readText()
        assertTrue(json.contains("executionSuccessful\": false"), json)
        assertTrue(json.contains("Workspace dependency resolution failed"), json)
    }

    @Test
    fun `dependency timeout defaults to sixty seconds and is configurable`(@TempDir dir: File) {
        val file = File(dir, "good.groovy").apply { writeText("") }
        val output = File(dir, "timeout.sarif")
        val waits = mutableListOf<Long>()
        fun runCheck(vararg options: String) = GlsCommand(
            FormatCommand(),
            CheckCommand(
                analyze = { _, _ -> DiagnosticsCollectionResult(emptyList(), emptyList(), emptyList()) },
                dependencyStatus = { _, timeoutSeconds ->
                    waits += timeoutSeconds
                    ResolutionStatus.Success
                },
                startWorkspace = { _, _ -> },
            ),
        ).parse(listOf("check", "--workspace", dir.path, *options, "--format", "sarif", "-o", output.path, file.path))

        runCheck()
        runCheck("--dependency-timeout", "600")

        assertEquals(listOf(60L, 600L), waits)
    }

    @Test
    fun `dependency timeout must be positive`(@TempDir dir: File) {
        val file = File(dir, "good.groovy").apply { writeText("") }
        val command = GlsCommand(
            FormatCommand(),
            CheckCommand(
                analyze = { _, _ -> DiagnosticsCollectionResult(emptyList(), emptyList(), emptyList()) },
                dependencyStatus = { _, _ -> error("an invalid timeout must not start a wait") },
                startWorkspace = { _, _ -> },
            ),
        )
        assertFailsWith<BadParameterValue> {
            command.parse(listOf("check", "--workspace", dir.path, "--dependency-timeout", "0", file.path))
        }
    }

    @Test
    fun `a timed out wait names the limit and the option`(@TempDir dir: File) {
        val file = File(dir, "good.groovy").apply { writeText("") }
        val command = GlsCommand(
            FormatCommand(),
            CheckCommand(
                analyze = { _, _ -> DiagnosticsCollectionResult(emptyList(), emptyList(), emptyList()) },
                dependencyStatus = { _, _ -> null },
                startWorkspace = { _, _ -> },
            ),
        )
        val printed = captureStdout {
            assertFailsWith<ProgramResult> {
                command.parse(
                    listOf("--no-color", "check", "--workspace", dir.path, "--dependency-timeout", "5", file.path),
                )
            }
        }
        assertTrue(printed.contains("within 5s") && printed.contains("--dependency-timeout"), printed)
    }

    @Test
    fun `workspace dependency warning is incomplete with its reason`(@TempDir dir: File) {
        val file = File(dir, "good.groovy").apply { writeText("") }
        val output = File(dir, "warning.sarif")
        val status = ResolutionStatus.Warning("ZERO_DEPENDENCIES", "declared dependencies unavailable")
        val command = GlsCommand(
            FormatCommand(),
            CheckCommand(
                analyze = { _, _ -> DiagnosticsCollectionResult(emptyList(), emptyList(), emptyList()) },
                dependencyStatus = { _, _ -> status },
                startWorkspace = { _, _ -> },
            ),
        )
        assertFailsWith<ProgramResult> {
            command.parse(
                listOf("check", "--workspace", dir.path, "--format", "sarif", "--output", output.path, file.path),
            )
        }
        val json = output.readText()
        assertTrue(json.contains("executionSuccessful\": false"), json)
        assertTrue(json.contains("ZERO_DEPENDENCIES"), json)
        assertTrue(json.contains("declared dependencies unavailable"), json)
        assertTrue(json.contains("workspace"), json)
    }

    @Test
    fun `workspace initialization failure is reported in sarif`(@TempDir dir: File) {
        val file = File(dir, "good.groovy").apply { writeText("") }
        val output = File(dir, "startup.sarif")
        val command = GlsCommand(
            FormatCommand(),
            CheckCommand(
                analyze = { _, _ -> DiagnosticsCollectionResult(emptyList(), emptyList(), emptyList()) },
                startWorkspace = { _, _ -> throw ExecutionException(IOException("startup unavailable")) },
            ),
        )
        val result = assertFailsWith<ProgramResult> {
            command.parse(
                listOf("check", "--workspace", dir.path, "--format", "sarif", "--output", output.path, file.path),
            )
        }
        assertEquals(1, result.statusCode)
        val json = output.readText()
        assertTrue(json.contains("executionSuccessful\": false"), json)
        assertTrue(json.contains("startup unavailable") && json.contains(file.name), json)
    }

    @Test
    fun `workspace initialization propagates wrapped cancellation and fatal errors`(@TempDir dir: File) {
        val file = File(dir, "good.groovy").apply { writeText("") }
        val failures = listOf(CancellationException("cancelled"), LinkageError("fatal"))
        failures.forEach { failure ->
            val command = GlsCommand(
                FormatCommand(),
                CheckCommand(
                    analyze = { _, _ -> DiagnosticsCollectionResult(emptyList(), emptyList(), emptyList()) },
                    startWorkspace = { _, _ -> throw ExecutionException(failure) },
                ),
            )
            val observed = assertFailsWith<Throwable> {
                command.parse(listOf("check", "--workspace", dir.path, file.path))
            }
            assertTrue(observed === failure)
        }
    }

    @Test
    fun `file only checks do not wait for workspace dependencies`(@TempDir dir: File) {
        val file = File(dir, "good.groovy").apply { writeText("class Good {}") }
        val command = GlsCommand(
            FormatCommand(),
            CheckCommand(
                analyze = { _, _ -> DiagnosticsCollectionResult(emptyList(), emptyList(), emptyList()) },
                dependencyStatus = { _, _ -> error("no workspace should be resolved") },
            ),
        )
        command.parse(listOf("check", file.path))
    }

    @Test
    fun `cancellation propagates`(@TempDir dir: File) {
        val file = File(dir, "cancel.groovy").apply { writeText("") }
        val command =
            GlsCommand(FormatCommand(), CheckCommand(analyze = { _, _ -> throw CancellationException("cancelled") }))
        assertFailsWith<CancellationException> { command.parse(listOf("check", file.path)) }
    }

    @Test
    fun `interruption propagates`(@TempDir dir: File) {
        val file = File(dir, "interrupted.groovy").apply { writeText("") }
        val interrupted = InterruptedException("interrupted")
        val command = GlsCommand(FormatCommand(), CheckCommand(analyze = { _, _ -> throw interrupted }))
        val observed = assertFailsWith<InterruptedException> { command.parse(listOf("check", file.path)) }
        assertTrue(observed === interrupted)
    }

    @Test
    fun `shutdown failure does not replace cancellation or fatal error`(@TempDir dir: File) {
        val file = File(dir, "cancel.groovy").apply { writeText("") }
        listOf(CancellationException("cancelled"), LinkageError("fatal")).forEach { failure ->
            val cleanup = IOException("shutdown failed")
            val command = GlsCommand(
                FormatCommand(),
                CheckCommand(
                    analyze = { _, _ -> throw failure },
                    stopServer = { server ->
                        server.shutdown().get()
                        throw cleanup
                    },
                ),
            )
            val observed = assertFailsWith<Throwable> { command.parse(listOf("check", file.path)) }
            assertTrue(observed === failure)
            assertEquals(listOf(cleanup), observed.suppressed.toList())
        }
    }

    @Test
    fun `fatal error propagates`(@TempDir dir: File) {
        val file = File(dir, "fatal.groovy").apply { writeText("") }
        val command = GlsCommand(FormatCommand(), CheckCommand(analyze = { _, _ -> throw LinkageError("fatal") }))
        assertFailsWith<LinkageError> { command.parse(listOf("check", file.path)) }
    }

    private fun captureStdout(block: () -> Unit): String {
        val output = ByteArrayOutputStream()
        val previous = System.out
        System.setOut(PrintStream(output))
        try {
            block()
        } finally {
            System.setOut(previous)
        }
        return output.toString()
    }
}
