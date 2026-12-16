// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.control.Phases
import org.codenarc.results.FileResults
import org.codenarc.results.Results
import org.codenarc.rule.AbstractRule
import org.codenarc.ruleregistry.RuleRegistryInitializer
import org.codenarc.ruleset.RuleSetUtil
import org.codenarc.source.SourceString
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Why CodeNarc's Jenkins CPS rules stay silent in gvy (#2257): one executed experiment per cause, each with a control
 * that shows the rule does fire once that cause is out of the way. [JenkinsCpsRulesFireTest] records the resulting
 * behaviour per file role through the provider.
 *
 * The experiments run gvy's own analyzer ([DefaultCodeAnalyzer], the server's [SingleFileSourceAnalyzer] and
 * [AnalysisPhaseSource]) on the shipped Jenkins profile; only the file name, the snippet or, for a counterfactual, a
 * test-only ruleset changes. Results are rule names, without lines.
 */
class JenkinsCpsRuleSilenceTest {

    private val profile = checkNotNull(ClasspathResourceLoader().load(JENKINS_PROFILE)) { "missing $JENKINS_PROFILE" }

    private val analyzer = DefaultCodeAnalyzer()

    private fun rulesFired(fileName: String, code: String, ruleset: String = profile): List<String> {
        val results = analyzer.analyze(sourceCode = code, fileName = fileName, rulesetContent = ruleset)
        return fileResultsOf(results).flatMap { it.violations }.map { it.rule.name }.sorted()
    }

    private fun fileResultsOf(results: Results): List<FileResults> = when (results) {
        is FileResults -> listOf(results)
        else -> results.children.flatMap { fileResultsOf(it as Results) }
    }

    /**
     * The rules of the shipped Jenkins profile, loaded from the ruleset file alone. Unlike an analysis, this skips any
     * `codenarc.properties` overrides; the test workspaces here have none.
     */
    private fun profileRules(): List<AbstractRule> {
        RuleRegistryInitializer().initializeRuleRegistry()
        return RuleSetUtil.loadRuleSetFile(JENKINS_PROFILE).rules.map { it as AbstractRule }
    }

    /** Cause A, all six kept rules: the rules carry a file name filter that the profile keeps. */
    @Test
    fun `every bundled Jenkins rule applies only to files named exactly Jenkinsfile`() {
        val fileNameFilters = profileRules().associate { it.name to it.applyToFileNames }

        assertEquals(CPS_RULES.associateWith { "Jenkinsfile" }, fileNameFilters.filterKeys { it in CPS_RULES })
        assertEquals(
            mapOf(
                "CatchException" to null,
                "CatchThrowable" to null,
                "ThrowException" to null,
                "UnusedVariable" to null,
            ),
            fileNameFilters.filterKeys { it !in CPS_RULES },
            "the profile's own rules apply to every file",
        )
    }

    @Test
    fun `the same source fires CPS rules only under the file name Jenkinsfile`() {
        val firedByName = listOf(
            "Jenkinsfile",
            "buildPlugin.groovy",
            "Helper.groovy",
            "Jenkinsfile.groovy",
            "Jenkinsfile.prod",
            "deploy.jenkinsfile",
        ).associateWith { rulesFired(it, ALL_KEPT_FIRE) }

        val onJenkinsfile = CPS_RULES.sorted() + "UnusedVariable"
        assertEquals(onJenkinsfile, firedByName.getValue("Jenkinsfile"))
        assertEquals(
            setOf(listOf("UnusedVariable")),
            firedByName.filterKeys { it != "Jenkinsfile" }.values.toSet(),
            "every other name keeps only the profile's own rules: $firedByName",
        )
    }

    /**
     * #2718: `ClassNotSerializable` is bundled with CodeNarc and does report a plain class, so it is the profile's
     * explicit exclusion, not the rule, that keeps it silent. The rule is also absent from the effective profile.
     */
    @Test
    fun `the profile excludes ClassNotSerializable that the bundled ruleset would report`() {
        val bundled = "ruleset {\n    ruleset('rulesets/jenkins.xml')\n}\n"
        val plainClass = "class Helper {\n    String name\n}\n"

        assertEquals(listOf("ClassNotSerializable"), rulesFired("Jenkinsfile", plainClass, bundled), "bundled rule")
        assertEquals(emptyList(), rulesFired("Jenkinsfile", plainClass), "profile")
        assertTrue("ClassNotSerializable" !in profileRules().map { it.name }, "effective Jenkins profile")
        assertEquals(CPS_RULES.sorted(), profileRules().map { it.name }.filter { it !in PROFILE_OWN_RULES }.sorted())
    }

    /** The counterfactual: with the file name filter cleared, a `vars/` script reports what a Jenkinsfile does. */
    @Test
    fun `with the file name filter cleared a vars script fires like a Jenkinsfile`() {
        val unfiltered = buildString {
            appendLine("ruleset {")
            appendLine("    ruleset('rulesets/jenkins.xml') {")
            CPS_RULES.forEach { rule -> appendLine("        $rule { applyToFileNames = '' }") }
            appendLine("    }")
            appendLine("}")
        }

        assertEquals(CPS_RULES.sorted(), rulesFired("buildPlugin.groovy", ALL_KEPT_FIRE, unfiltered))
    }

    /**
     * Cause B, the five rules that ask for [Phases.SEMANTIC_ANALYSIS]: gvy compiles the file to that phase with only
     * Groovy's own modules on the class path. A Jenkins annotation (`@NonCPS`, which Jenkins imports by default, or
     * `@Library`) does not resolve, the compile fails, the source has no AST and those rules skip the whole file.
     * `ClosureInGString` runs on the default phase and still fires.
     */
    @Test
    fun `five of the six kept rules ask for a semantic-analysis AST`() {
        val phases = profileRules().filter { it.name in CPS_RULES }.associate { it.name to it.compilerPhase }

        val expected = CPS_RULES.associateWith { rule ->
            if (rule == "ClosureInGString") Phases.CONVERSION else Phases.SEMANTIC_ANALYSIS
        }
        assertEquals(expected, phases)
    }

    @Test
    fun `an unresolved Jenkins annotation silences every semantic-analysis rule for the whole file`() {
        val firedByAddition = mapOf(
            "nothing" to "",
            "@NonCPS method" to "@NonCPS\ndef helper() {}\n",
            "NonCPS import" to "import com.cloudbees.groovy.cps.NonCPS\n",
            "@Library" to "@Library('lib') _\n",
        ).mapValues { (_, addition) -> rulesFired("Jenkinsfile", addition + ALL_KEPT_FIRE) }

        val expected = mapOf(
            "nothing" to CPS_RULES.sorted() + "UnusedVariable",
            "@NonCPS method" to listOf("ClosureInGString", "UnusedVariable"),
            "NonCPS import" to listOf("ClosureInGString", "UnusedVariable"),
            "@Library" to listOf("ClosureInGString", "UnusedVariable"),
        )
        assertEquals(expected, firedByAddition)
    }

    /** The counterfactual for cause B: once `@NonCPS` resolves, all five semantic-analysis rules fire again. */
    @Test
    fun `with NonCPS resolvable every semantic-analysis rule fires again`() {
        val withResolvableNonCps = RESOLVABLE_NON_CPS + "@NonCPS\ndef helper() {}\n\n" + ALL_KEPT_FIRE

        assertEquals(CPS_RULES.sorted() + "UnusedVariable", rulesFired("Jenkinsfile", withResolvableNonCps))
    }

    /**
     * Shows the compile failure behind cause B. The AST assertion uses gvy's real [AnalysisPhaseSource]; the error text
     * comes from a separate facade parse with the default (empty) class path rather than the server's Groovy module
     * jars, so it is illustrative of the message, not the exact compile the rules saw.
     */
    @Test
    fun `gvy's semantic-analysis source has no AST when NonCPS does not resolve`() {
        val withNonCps = "@NonCPS\ndef helper() {}\n"
        val source =
            AnalysisPhaseSource(SourceString(withNonCps), Phases.SEMANTIC_ANALYSIS, URI.create(JENKINSFILE_URI))
        val parsed = GroovyParserFacade().parse(
            ParseRequest(
                uri = URI.create(JENKINSFILE_URI),
                content = withNonCps,
                compilePhase = Phases.SEMANTIC_ANALYSIS,
                parseMode = ParseMode.MINIMAL,
            ),
        )
        val errors = parsed.diagnostics.map { it.message }

        source.use { assertNull(it.ast, "the rules see no AST") }
        assertTrue(errors.any { "unable to resolve class NonCPS" in it }, "compile errors: $errors")
    }

    /**
     * `CpsCallFromNonCpsMethod` works through gvy wherever it can see a non-CPS context without resolving `@NonCPS`:
     * a constructor is never CPS-transformed (C3). The rule exempts `echo`, `properties` and `getContext` by design;
     * the kb treats `echo` from non-CPS code as silent until L2 decides (C4s), so this is not recorded as a miss.
     */
    @Test
    fun `CpsCallFromNonCpsMethod fires on a step called from a constructor but not on echo`() {
        val constructorCalling = { step: String ->
            "class Deployer implements Serializable {\n    Deployer(script) {\n        script.$step('x')\n    }\n}\n"
        }

        assertEquals(listOf("CpsCallFromNonCpsMethod"), rulesFired("Jenkinsfile", constructorCalling("sh")))
        assertEquals(emptyList(), rulesFired("Jenkinsfile", constructorCalling("echo")))
    }

    /**
     * The counterfactual for `@NonCPS` ([RESOLVABLE_NON_CPS]) lets the rule see the non-CPS method. Nothing else
     * about the snippet changes.
     */
    @Test
    fun `CpsCallFromNonCpsMethod fires in a NonCPS method once the annotation resolves`() {
        val nonCpsCalling = { step: String -> "@NonCPS\ndef f(script) {\n    script.$step('x')\n}\n" }

        assertEquals(emptyList(), rulesFired("Jenkinsfile", nonCpsCalling("sh")), "NonCPS unresolved")
        assertEquals(
            listOf("CpsCallFromNonCpsMethod"),
            rulesFired("Jenkinsfile", RESOLVABLE_NON_CPS + nonCpsCalling("sh")),
        )
        assertEquals(emptyList(), rulesFired("Jenkinsfile", RESOLVABLE_NON_CPS + nonCpsCalling("echo")))
    }

    /** Cause C: the rule reads the declared AST type; `def` is dynamic. */
    @Test
    fun `ExpressionInCpsMethodNotSerializable sees declared types only`() {
        val declaring = { declaration: String -> "def go() {\n    $declaration s = new Scanner('x')\n    echo s\n}\n" }

        assertEquals(emptyList(), rulesFired("Jenkinsfile", declaring("def")))
        assertEquals(listOf("ExpressionInCpsMethodNotSerializable"), rulesFired("Jenkinsfile", declaring("Scanner")))
    }

    /** Cause C: the rule matches the receiver's static type against `Iterable` and `CharSequence`. */
    @Test
    fun `ForbiddenCallInCpsMethod sees static receiver types only`() {
        val sortCall = "    list.sort { a, b -> a <=> b }\n"

        val firedByReceiver = mapOf(
            "untyped parameter" to rulesFired("Jenkinsfile", "def f(list) {\n$sortCall}\n"),
            "def variable" to rulesFired("Jenkinsfile", "def f() {\n    def list = [3, 1]\n$sortCall}\n"),
            "List parameter" to rulesFired("Jenkinsfile", "def f(List list) {\n$sortCall}\n"),
            "list literal" to rulesFired("Jenkinsfile", "[3, 1].sort { a, b -> a <=> b }\n"),
        )

        val expected = mapOf(
            "untyped parameter" to emptyList(),
            "def variable" to emptyList(),
            "List parameter" to listOf("ForbiddenCallInCpsMethod"),
            "list literal" to listOf("ForbiddenCallInCpsMethod"),
        )
        assertEquals(expected, firedByReceiver)
    }

    private companion object {
        const val JENKINS_PROFILE = "codenarc/rulesets/frameworks/jenkins.groovy"
        const val JENKINSFILE_URI = "file:///workspace/Jenkinsfile"

        /**
         * A test-only annotation with the real name, declared in the analysed file itself (through its `package` line)
         * so it resolves without the Jenkins class path. It shows what is missing; it is not a proposed fix.
         */
        const val RESOLVABLE_NON_CPS = "package com.cloudbees.groovy.cps\n\n@interface NonCPS {}\n\n"

        /**
         * The profile's own rules that are not bundled Jenkins rules. Pinned on purpose: update this set when
         * `jenkins.groovy` adds or removes one of its own rules.
         */
        val PROFILE_OWN_RULES = setOf("CatchException", "CatchThrowable", "ThrowException", "UnusedVariable")

        /** The bundled Jenkins rules the profile keeps: `rulesets/jenkins.xml` less `ClassNotSerializable` (#2718). */
        val CPS_RULES = listOf(
            "ClosureInGString",
            "CpsCallFromNonCpsMethod",
            "ExpressionInCpsMethodNotSerializable",
            "ForbiddenCallInCpsMethod",
            "ObjectOverrideOnlyNonCpsMethods",
            "ParameterOrReturnTypeNotSerializable",
        )

        /** One file on which, named `Jenkinsfile`, each of the six kept rules fires once. */
        val ALL_KEPT_FIRE = """
            class Deployer implements Serializable {
                Deployer(script) {
                    script.sh('make')
                }

                String toString() { 'deployer' }
            }

            void build(Thread worker) {
                Scanner input = new Scanner('x')
                [3, 1].sort { a, b -> a <=> b }
            }

            def x = 1
            echo "value ${'$'}{-> x}"
        """.trimIndent() + "\n"
    }
}
