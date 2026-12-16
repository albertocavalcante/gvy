// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.gvy.diagnostics.api.DiagnosticConfiguration
import com.github.albertocavalcante.gvy.diagnostics.api.WorkspaceContext
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.control.Phases
import org.codenarc.rule.AbstractRule
import org.codenarc.ruleregistry.RuleRegistryInitializer
import org.codenarc.ruleset.RuleSetUtil
import org.codenarc.source.SourceCode
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A file that does not compile for analysis silences every rule that needs a semantic AST. Exactly one hint says so
 * (#2749), only when such a rule asked for the AST. Runs the provider on the shipped Jenkins profile.
 */
class SkippedRulesReportTest {
    @TempDir
    lateinit var root: Path

    private val context by lazy {
        object : WorkspaceContext {
            override val root: Path = this@SkippedRulesReportTest.root
            override fun getConfiguration() = object : DiagnosticConfiguration {
                override val isEnabled = true
                override val propertiesFile: String? = null
                override val autoDetectConfig = true
            }
        }
    }

    private fun skipHints(diagnostics: List<Diagnostic>) = diagnostics.filter {
        it.code?.left == SkippedRulesReport.CODE
    }

    private fun analyzeJenkinsfile(code: String): List<Diagnostic> {
        val file = root.resolve("Jenkinsfile").also { it.writeText(code) }
        return runBlocking { CodeNarcDiagnosticProvider(context).analyze(code, file.toUri()) }
    }

    /** The Jenkins profile rules that ask for an AST past the default phase and apply to a file named Jenkinsfile. */
    private fun astNeedingRules(): List<String> {
        RuleRegistryInitializer().initializeRuleRegistry()
        return RuleSetUtil.loadRuleSetFile("codenarc/rulesets/frameworks/jenkins.groovy").rules
            .map { it as AbstractRule }
            .filter { it.compilerPhase != SourceCode.DEFAULT_COMPILER_PHASE && it.applyToFileNames == "Jenkinsfile" }
            .map { it.name }
    }

    private fun analyzeWith(ruleset: String, code: String): Pair<List<String>, SkippedRulesReport?> {
        val outcome = DefaultCodeAnalyzer().analyzeWithReport(code, "Jenkinsfile", ruleset)
        return outcome.results.violations.map { it.rule.name } to outcome.skippedRules
    }

    @Test
    fun `a Jenkinsfile with NonCPS gets exactly one hint naming the class and the skipped rules`() {
        val needing = astNeedingRules()
        assertTrue(needing.isNotEmpty(), "the Jenkins profile has AST-needing rules")

        val hints = skipHints(analyzeJenkinsfile("@NonCPS\ndef helper() {}\n"))

        val hint = hints.single()
        assertEquals(DiagnosticSeverity.Hint, hint.severity)
        assertEquals("CodeNarc", hint.source)
        assertTrue("unable to resolve class NonCPS" in hint.message, hint.message)
        assertTrue(hint.message.startsWith("${needing.size} CodeNarc rules skipped: "), hint.message)
        assertEquals(0, hint.range.start.line, "the position of the first error")
        needing.forEach { assertTrue(it in hint.message || needing.size > 5, "$it in ${hint.message}") }
    }

    @Test
    fun `a Jenkinsfile that compiles gets no hint`() {
        assertEquals(emptyList(), skipHints(analyzeJenkinsfile("def x = 1\necho \"value \${x}\"\n")))
    }

    @Test
    fun `a rule set with no AST-needing rule gets no hint even when the file does not compile`() {
        val (fired, report) = analyzeWith(
            "ruleset {\n    CatchThrowable\n}\n",
            "@NonCPS\ndef helper() {\n    try { } catch (Throwable t) { }\n}\n",
        )

        assertEquals(listOf("CatchThrowable"), fired)
        assertNull(report)
    }

    @Test
    fun `rules that never reach the AST are not counted as skipped`() {
        val needing = astNeedingRules()
        // A file name the Jenkins rules do not apply to: they never ask for the AST, so nothing was skipped.
        val outcome = DefaultCodeAnalyzer().analyzeWithReport(
            "@NonCPS\ndef helper() {}\n",
            "helper.groovy",
            checkNotNull(ClasspathResourceLoader().load("codenarc/rulesets/frameworks/jenkins.groovy")),
        )

        assertTrue(needing.isNotEmpty())
        assertNull(outcome.skippedRules)
    }

    @Test
    fun `the message counts rules, quotes the error and is singular for one rule`() {
        assertEquals(
            "1 CodeNarc rule skipped: the file does not compile for analysis (unable to resolve class X). " +
                "Skipped: A. They run once the file compiles.",
            SkippedRulesReport(listOf("A"), "unable to resolve class X").message(),
        )
        assertTrue(
            SkippedRulesReport(listOf("A", "B", "C", "D", "E", "F", "G"), "r").message()
                .contains("Skipped: A, B, C, D, E and 2 more."),
        )
    }

    @Test
    fun `the first failure leads and rule names are merged without duplicates`() {
        val report = SkippedRulesReport.of(
            listOf(
                CompileFailure("first", 2, 4, listOf("B", "A")),
                CompileFailure("second", 9, 9, listOf("A", "C")),
            ),
        )

        assertEquals(SkippedRulesReport(listOf("A", "B", "C"), "first", 2, 4), report)
        assertNull(SkippedRulesReport.of(listOf(CompileFailure("none asked", 0, 0))))
        assertNull(SkippedRulesReport.of(emptyList()))
    }

    @Test
    fun `the compile for analysis stops at semantic analysis`() {
        assertTrue(Phases.SEMANTIC_ANALYSIS > SourceCode.DEFAULT_COMPILER_PHASE)
    }
}
