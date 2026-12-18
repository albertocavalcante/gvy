// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.gvy.diagnostics.api.DiagnosticConfiguration
import com.github.albertocavalcante.gvy.diagnostics.api.WorkspaceContext
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.control.Phases
import org.codenarc.results.Results
import org.codenarc.rule.AbstractRule
import org.codenarc.ruleregistry.RuleRegistryInitializer
import org.codenarc.ruleset.RuleSetUtil
import org.codenarc.source.SourceCode
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A file that does not compile for analysis silences every rule that needs a semantic AST. Exactly one hint says so
 * (#2749), only when such a rule asked for the AST. Runs the provider on the shipped Jenkins profile.
 *
 * `@NonCPS` stands for an unresolved class here: the provider's default resolver has no Jenkins default imports, and
 * [DefaultCodeAnalyzer] alone compiles as plain Groovy. With the server's imports it resolves (#2257), which
 * [JenkinsCpsRulesFireTest] records; a plugin class such as `hudson.model.Result` still does not (#2751).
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
            .filter { it.compilerPhase != SourceCode.DEFAULT_COMPILER_PHASE }
            .filter { it.applyToFileNames == null || it.applyToFileNames == "Jenkinsfile" }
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
        assertTrue("gvy's analysis cannot see class NonCPS yet" in hint.message, hint.message)
        assertTrue("the file itself may be fine" in hint.message, hint.message)
        assertFalse("compiles" in hint.message, hint.message)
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
        // A file name that only some of the Jenkins rules apply to (#2257, cause A): the rules that keep CodeNarc's
        // `Jenkinsfile` filter never ask for the AST, so only the others are counted as skipped.
        val outcome = DefaultCodeAnalyzer().analyzeWithReport(
            "@NonCPS\ndef helper() {}\n",
            "helper.groovy",
            checkNotNull(ClasspathResourceLoader().load("codenarc/rulesets/frameworks/jenkins.groovy")),
        )
        val skipped = checkNotNull(outcome.skippedRules).ruleNames

        assertTrue(JENKINSFILE_ONLY_RULES.all { it in needing }, "$needing")
        assertEquals(needing.filter { it !in JENKINSFILE_ONLY_RULES }.sorted(), skipped)
    }

    @Test
    fun `the message counts rules, is singular for one rule and caps the list`() {
        assertEquals(
            "1 CodeNarc rule skipped: the file does not compile for analysis (unexpected token: }). Skipped: A.",
            SkippedRulesReport(listOf("A"), "unexpected token: }").message(),
        )
        assertTrue(
            SkippedRulesReport(listOf("A", "B", "C", "D", "E", "F", "G"), "r").message()
                .contains("Skipped: A, B, C, D, E and 2 more."),
        )
    }

    @Test
    fun `an unresolved class is worded as an analysis limit that names it`() {
        val expected = "1 CodeNarc rule skipped: gvy's analysis cannot see class %s yet " +
            "(for example a shared-library or plugin class); the file itself may be fine. Skipped: A."
        listOf(
            "unable to resolve class org.example.Helper" to "org.example.Helper",
            "unable to resolve class NonCPS for annotation" to "NonCPS",
            "unable to resolve class Outer\$Inner" to "Outer\$Inner",
        ).forEach { (reason, name) ->
            val message = SkippedRulesReport(listOf("A"), reason).message()
            assertEquals(expected.format(name), message)
            assertFalse("compiles" in message, message)
        }
    }

    @Test
    fun `the payload keeps its shape whatever the wording`() {
        val report = SkippedRulesReport.of(
            listOf(CompileFailure("unable to resolve class X", 3, 1, listOf("B", "A"))),
        )
        assertEquals(SkippedRulesReport(listOf("A", "B"), "unable to resolve class X", 3, 1), report)
        assertEquals("CodeNarcRulesSkipped", SkippedRulesReport.CODE)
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

    /** The shipped Jenkins profile's rule selection (it excludes ClassNotSerializable) with rules disabled. */
    private fun profileWithDisabled(vararg rules: String) = buildString {
        appendLine("ruleset {")
        appendLine("    ruleset('rulesets/jenkins.xml') {")
        appendLine("        exclude 'ClassNotSerializable'")
        rules.forEach { appendLine("        $it { enabled = false }") }
        appendLine("    }")
        appendLine("}")
    }

    @Test
    fun `a disabled rule is not counted or listed as skipped`() {
        val needing = astNeedingRules()
        val disabled = needing.first()
        val code = "@NonCPS\ndef helper() {}\n"

        val report = assertNotNull(
            DefaultCodeAnalyzer().analyzeWithReport(code, "Jenkinsfile", profileWithDisabled(disabled)).skippedRules,
        )

        assertEquals(needing.filter { it != disabled }.sorted(), report.ruleNames)
    }

    @Test
    fun `no hint when every AST-needing rule is disabled`() {
        val code = "@NonCPS\ndef helper() {}\n"

        val outcome = DefaultCodeAnalyzer().analyzeWithReport(
            code,
            "Jenkinsfile",
            profileWithDisabled(*astNeedingRules().toTypedArray()),
        )

        assertNull(outcome.skippedRules)
    }

    @Test
    fun `a syntax error gets no hint because the compiler error already says so`() {
        assertEquals(emptyList(), skipHints(analyzeJenkinsfile("def x = (\n")))
    }

    @Test
    fun `an empty Jenkinsfile gets no hint`() {
        assertEquals(emptyList(), skipHints(analyzeJenkinsfile("")))
    }

    @Test
    fun `the hint is a zero-width Hint at the unresolved annotation with a data payload`() {
        val needing = astNeedingRules()

        val hint = skipHints(analyzeJenkinsfile("def a = 1\necho a\n@NonCPS\ndef helper() {}\n")).single()

        assertEquals(DiagnosticSeverity.Hint, hint.severity)
        assertEquals("CodeNarc", hint.source)
        assertEquals(SkippedRulesReport.CODE, hint.code.left)
        assertEquals(2, hint.range.start.line, "@NonCPS is on line 3")
        assertEquals(0, hint.range.start.character)
        assertEquals(hint.range.start, hint.range.end)
        assertEquals(
            mapOf("skippedRules" to needing.sorted(), "reason" to "unable to resolve class NonCPS for annotation"),
            hint.data,
        )
    }

    @Test
    fun `the hint position stays inside the line`() {
        val diagnostic = runBlocking {
            CodeNarcDiagnosticProvider(
                context,
                codeAnalyzer = object : ReportingCodeAnalyzer {
                    override fun analyze(
                        sourceCode: String,
                        fileName: String,
                        rulesetContent: String,
                        propertiesFile: String?,
                    ) = analyzeWithReport(sourceCode, fileName, rulesetContent, propertiesFile).results

                    override fun analyzeWithReport(
                        sourceCode: String,
                        fileName: String,
                        rulesetContent: String,
                        propertiesFile: String?,
                        compileProfile: AnalysisCompileProfile,
                    ) = AnalysisOutcome(
                        DefaultCodeAnalyzer().analyze("def x = 1\n", "a.groovy", "ruleset {\n}\n"),
                        SkippedRulesReport(listOf("A"), "r", line = 99, character = 99),
                    )
                },
            ).analyze("ab\ncd", root.resolve("a.groovy").toUri())
        }.single { it.code?.left == SkippedRulesReport.CODE }

        assertEquals(Position(1, 2), diagnostic.range.start)
    }

    @Test
    fun `a plain CodeAnalyzer gives no hint and no failure`() {
        val plain = object : CodeAnalyzer {
            override fun analyze(
                sourceCode: String,
                fileName: String,
                rulesetContent: String,
                propertiesFile: String?,
            ): Results = DefaultCodeAnalyzer().analyze("def x = 1\n", "a.groovy", "ruleset {\n}\n")
        }
        val file = root.resolve("Jenkinsfile").also { it.writeText("@NonCPS\ndef x = 1\n") }

        val diagnostics = runBlocking {
            CodeNarcDiagnosticProvider(context, codeAnalyzer = plain).analyze("@NonCPS\ndef x = 1\n", file.toUri())
        }

        assertEquals(emptyList(), skipHints(diagnostics))
    }

    private companion object {
        const val JENKINS_PROFILE = "codenarc/rulesets/frameworks/jenkins.groovy"
    }
}
