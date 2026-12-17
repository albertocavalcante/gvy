// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.gvy.diagnostics.api.DiagnosticConfiguration
import com.github.albertocavalcante.gvy.diagnostics.api.WorkspaceContext
import kotlinx.coroutines.runBlocking
import org.codenarc.results.FileResults
import org.codenarc.results.Results
import org.codenarc.rule.AbstractRule
import org.codenarc.rule.Rule
import org.codenarc.rule.Violation
import org.codenarc.rule.unused.UnusedVariableRule
import org.codenarc.source.SourceCode
import org.eclipse.lsp4j.Diagnostic
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Every bundled CodeNarc diagnostic links its code to the rule's page (#2750), through the real provider. The
 * expected URLs were checked against the CodeNarc 3.7.0 documentation sources (`docs/codenarc-rules-RULESET.md`,
 * tag `v3.7.0`) and the published site, where the heading `## Name Rule` becomes the anchor `#name-rule`.
 */
class CodeNarcRuleDocLinkTest {
    @TempDir
    lateinit var root: Path

    private fun context() = object : WorkspaceContext {
        override val root: Path = this@CodeNarcRuleDocLinkTest.root
        override fun getConfiguration() = object : DiagnosticConfiguration {
            override val isEnabled = true
            override val propertiesFile: String? = null
            override val autoDetectConfig = false
        }
    }

    private fun resolverFor(ruleset: String) = object : RulesetResolver {
        override fun resolve(context: WorkspaceContext) = RulesetConfiguration(ruleset)
    }

    private fun hrefs(diagnostics: List<Diagnostic>) = diagnostics.associate {
        it.code.left to it.codeDescription?.href
    }

    @Test
    fun `a Jenkins rule links to the Jenkins page`() {
        val code = "import com.cloudbees.groovy.cps.NonCPS\n\n@NonCPS\ndef f(script) {\n    script.sh('x')\n}\n"
        val file = root.resolve("Jenkinsfile").also { it.writeText(code) }

        val diagnostics = runBlocking { CodeNarcDiagnosticProvider(context()).analyze(code, file.toUri()) }

        assertEquals(
            "https://codenarc.org/codenarc-rules-jenkins.html#cpscallfromnoncpsmethod-rule",
            hrefs(diagnostics)["CpsCallFromNonCpsMethod"],
        )
    }

    @Test
    fun `rules of the unused, basic and formatting sets link to their own pages`() {
        val ruleset = "ruleset { ruleset('rulesets/unused.xml')\n ruleset('rulesets/basic.xml')\n " +
            "ruleset('rulesets/formatting.xml') }"
        val code = "def f() {\n    def unused = 1\n    try { } catch (Throwable t) { }\n}  \n"

        val found = hrefs(
            CodeNarcDiagnosticProvider(context(), rulesetResolver = resolverFor(ruleset))
                .analyzeAndGetDiagnostics(code, "Example.groovy"),
        )

        assertEquals("https://codenarc.org/codenarc-rules-unused.html#unusedvariable-rule", found["UnusedVariable"])
        assertEquals("https://codenarc.org/codenarc-rules-basic.html#emptycatchblock-rule", found["EmptyCatchBlock"])
        assertEquals(
            "https://codenarc.org/codenarc-rules-formatting.html#trailingwhitespace-rule",
            found["TrailingWhitespace"],
        )
    }

    @Test
    fun `two rules whose heading has no Rule suffix link to the anchor the site publishes`() {
        val rules = CodeNarcRuleDocs.hrefsByRuleClass
        assertEquals(
            "https://codenarc.org/codenarc-rules-basic.html#throwexceptionfromfinallyblock",
            rules["org.codenarc.rule.basic.ThrowExceptionFromFinallyBlockRule"],
        )
        assertEquals(
            "https://codenarc.org/codenarc-rules-formatting.html#missingblanklinebeforeannotatedfield",
            rules["org.codenarc.rule.formatting.MissingBlankLineBeforeAnnotatedFieldRule"],
        )
    }

    /** A custom rule reusing a bundled name, and a subclass of a bundled rule, are not CodeNarc's: no link. */
    @Test
    fun `an unknown rule gets no codeDescription even under a bundled rule name`() {
        val rules = listOf(
            CustomRule("MyCompanyRule"),
            CustomRule("UnusedVariable"),
            object : UnusedVariableRule() {},
        )

        val diagnostics = diagnosticsFor(rules)

        assertEquals(listOf("MyCompanyRule", "UnusedVariable", "UnusedVariable"), diagnostics.map { it.code.left })
        diagnostics.forEach { assertNull(it.codeDescription) }
    }

    /** A jar without the data (minimized, shaded) must cost the links, never the diagnostics. */
    @Test
    fun `missing CodeNarc data yields no links, not an exception, and a missing rule set only costs its own links`() {
        assertEquals(emptyMap(), CodeNarcRuleDocs.linksFrom { null })
        val withoutRuleSets = CodeNarcRuleDocs.build { path ->
            if (path.startsWith("rulesets/jenkins")) null else javaClass.classLoader.getResource(path)?.readText()
        }
        assertTrue(withoutRuleSets.isNotEmpty())
        assertNull(withoutRuleSets["org.codenarc.rule.jenkins.CpsCallFromNonCpsMethodRule"])
        assertNotNull(withoutRuleSets["org.codenarc.rule.basic.EmptyCatchBlockRule"])
    }

    @Test
    fun `golden hrefs across rule sets`() {
        val golden = mapOf(
            "org.codenarc.rule.jenkins.CpsCallFromNonCpsMethodRule" to
                "codenarc-rules-jenkins.html#cpscallfromnoncpsmethod-rule",
            "org.codenarc.rule.unused.UnusedVariableRule" to "codenarc-rules-unused.html#unusedvariable-rule",
            "org.codenarc.rule.basic.EmptyCatchBlockRule" to "codenarc-rules-basic.html#emptycatchblock-rule",
            "org.codenarc.rule.formatting.TrailingWhitespaceRule" to
                "codenarc-rules-formatting.html#trailingwhitespace-rule",
            "org.codenarc.rule.naming.ClassNameRule" to "codenarc-rules-naming.html#classname-rule",
            "org.codenarc.rule.basic.ThrowExceptionFromFinallyBlockRule" to
                "codenarc-rules-basic.html#throwexceptionfromfinallyblock",
            "org.codenarc.rule.formatting.MissingBlankLineBeforeAnnotatedFieldRule" to
                "codenarc-rules-formatting.html#missingblanklinebeforeannotatedfield",
            "org.codenarc.rule.grails.GrailsPublicControllerMethodRule" to
                "codenarc-rules-grails.html#grailspubliccontrollermethod-rule-disabled",
        )

        golden.forEach { (className, tail) ->
            assertEquals("https://codenarc.org/$tail", CodeNarcRuleDocs.hrefsByRuleClass[className], className)
        }
    }

    private class CustomRule(private var ruleName: String) : AbstractRule() {
        private var rulePriority = 2

        override fun getName(): String = ruleName
        override fun setName(name: String) {
            ruleName = name
        }

        override fun getPriority(): Int = rulePriority
        override fun setPriority(priority: Int) {
            rulePriority = priority
        }

        override fun applyTo(sourceCode: SourceCode, violations: MutableList<Violation>) = Unit
    }

    /** Runs the provider over a stub analyzer that reports one violation of each of [rules]. */
    private fun diagnosticsFor(rules: List<Rule>): List<Diagnostic> {
        val analyzer = object : CodeAnalyzer {
            override fun analyze(
                sourceCode: String,
                fileName: String,
                rulesetContent: String,
                propertiesFile: String?,
            ): Results = FileResults(
                fileName,
                rules.map { r ->
                    Violation().apply {
                        rule = r
                        lineNumber = 1
                        message = "m"
                    }
                },
            )
        }
        return CodeNarcDiagnosticProvider(context(), codeAnalyzer = analyzer)
            .analyzeAndGetDiagnostics("def a = 1\n", "Example.groovy", URI("file:///Example.groovy"))
    }

    @Test
    fun `the skipped rules hint is gvy's and gets no CodeNarc link`() {
        // The provider's default resolver has no Jenkins default imports, so the annotation does not resolve.
        val code = "@NonCPS\ndef helper() {}\n"
        val file = root.resolve("Jenkinsfile").also { it.writeText(code) }

        val diagnostics = runBlocking { CodeNarcDiagnosticProvider(context()).analyze(code, file.toUri()) }

        val hint = diagnostics.single { it.code.left == SkippedRulesReport.CODE }
        assertNull(hint.codeDescription)
    }

    @Test
    fun `every rule of every shipped rule set has a link and the rule set list matches the jar`() {
        val jar = ZipFile(Path.of(Rule::class.java.protectionDomain.codeSource.location.toURI()).toFile())
        val shipped = jar.use { zip ->
            zip.entries().asSequence().map { it.name }
                .filter { it.startsWith("rulesets/") && it.endsWith(".xml") }
                .map { it.removePrefix("rulesets/").removeSuffix(".xml") }.toSet()
        }
        assertEquals(shipped, CodeNarcRuleDocs.RULE_SETS.toSet())

        val ruleCount = CodeNarcRuleDocs.RULE_SETS.sumOf { set ->
            Regex("<rule\\s+class").findAll(
                checkNotNull(CodeNarcRuleDocs::class.java.classLoader.getResource("rulesets/$set.xml")).readText(),
            ).count()
        }
        assertEquals(ruleCount, CodeNarcRuleDocs.hrefsByRuleClass.size)
        assertTrue(
            CodeNarcRuleDocs.hrefsByRuleClass.values.all {
                it.startsWith("https://codenarc.org/codenarc-rules-")
            },
        )
        assertNotNull(CodeNarcRuleDocs.hrefsByRuleClass["org.codenarc.rule.jenkins.CpsCallFromNonCpsMethodRule"])
    }
}
