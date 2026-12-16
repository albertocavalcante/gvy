// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import org.codenarc.results.Results
import org.codenarc.rule.Violation
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Rules that ask for an AST past CodeNarc's default phase are served by gvy's analysis compile, which does not run
 * the AST transforms of the linted text, and still report what they report on CodeNarc's own compile.
 */
class CodeNarcAnalysisPolicyTest {
    @TempDir
    lateinit var dir: Path

    private val analyzer = DefaultCodeAnalyzer()

    private fun xmlRuleset(ruleClass: String): String =
        "<?xml version='1.0'?><ruleset xmlns='http://codenarc.org/ruleset/1.0'><rule class='$ruleClass'/></ruleset>"

    private val missingOverrideRuleset = xmlRuleset("org.codenarc.rule.enhanced.MissingOverrideAnnotationRule")

    private fun jenkinsProfile(): String = checkNotNull(
        DefaultCodeAnalyzer::class.java.classLoader.getResourceAsStream("codenarc/rulesets/frameworks/jenkins.groovy"),
    ).use { it.reader().readText() }

    /** A class whose compile-time check writes [marker] when it runs. */
    private fun transformFixture(marker: Path): String = """
        import groovy.transform.ASTTest
        import org.codehaus.groovy.control.CompilePhase

        @ASTTest(
            phase = CompilePhase.SEMANTIC_ANALYSIS,
            value = { new File('${marker.invariantSeparatorsPathString}').text = 'ran' }
        )
        class Fixture implements Serializable {
            String toString() { '' }
        }
    """.trimIndent() + "\n"

    /** A results node already reports the violations of the nodes under it. */
    private fun violationsOf(results: Results): List<Violation> = results.violations

    private fun newMarker(): Path = Files.createTempDirectory(dir, "marker").resolve("marker.txt")

    @Test
    fun `a Jenkins profile analysis does not run compile-time code of the source`() {
        val marker = newMarker()

        val results = analyzer.analyze(transformFixture(marker), "Jenkinsfile", jenkinsProfile())

        assertFalse(Files.exists(marker), "the source's compile-time check ran during analysis")
        assertTrue(violationsOf(results).any { it.rule.name == "ObjectOverrideOnlyNonCpsMethods" }, "no AST was built")
    }

    @Test
    fun `a rule that needs a later compiler phase does not run compile-time code of the source`() {
        val marker = newMarker()

        val results = analyzer.analyze(transformFixture(marker), "Fixture.groovy", missingOverrideRuleset)

        assertFalse(Files.exists(marker), "the source's compile-time check ran during analysis")
        assertEquals(listOf("MissingOverrideAnnotation"), violationsOf(results).map { it.rule.name })
    }

    @Test
    fun `a rule that needs a later compiler phase still reports its violation`() {
        val source = "class Greeter {\n    String toString() { 'greeter' }\n}\n"

        val violations = violationsOf(analyzer.analyze(source, "Greeter.groovy", missingOverrideRuleset))

        assertEquals(listOf("MissingOverrideAnnotation"), violations.map { it.rule.name })
        assertEquals(2, violations.single().lineNumber, violations.toString())
    }

    @Test
    fun `a rule that needs a later compiler phase reports nothing for a source that does not compile`() {
        val source = "class Broken {\n    String toString() { unknownCall( }\n"

        val violations = violationsOf(analyzer.analyze(source, "Broken.groovy", missingOverrideRuleset))

        assertTrue(violations.isEmpty(), violations.toString())
    }

    @Test
    fun `a rule that needs a later compiler phase reports nothing for a class with an unresolved superclass`() {
        val source = "class G extends Missing {\n    String toString() { '' }\n}\n"

        val violations = violationsOf(analyzer.analyze(source, "G.groovy", missingOverrideRuleset))

        assertTrue(violations.isEmpty(), violations.toString())
    }

    @Test
    fun `a Jenkinsfile that imports a Groovy module class still gets later-phase findings`() {
        val source = "import groovy.json.JsonOutput\n\n" +
            "class Helper implements Serializable {\n    String toString() { 'x' }\n}\n"

        val violations = violationsOf(analyzer.analyze(source, "Jenkinsfile", jenkinsProfile()))

        assertEquals(
            listOf(4),
            violations.filter { it.rule.name == "ObjectOverrideOnlyNonCpsMethods" }.map { it.lineNumber },
        )
    }
}
