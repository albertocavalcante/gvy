// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.gvy.diagnostics.api.DiagnosticConfiguration
import com.github.albertocavalcante.gvy.diagnostics.api.WorkspaceContext
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.runtime.DefaultGroovyMethods
import org.codenarc.rule.Rule
import org.codenarc.ruleregistry.RuleRegistryInitializer
import org.codenarc.ruleset.RuleSetUtil
import org.codenarc.ruleset.XmlReaderRuleSet
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The documented way for a workspace that is not detected as Jenkins (a shared library without `vars/` scripts) to opt
 * in to gvy's Jenkins CodeNarc profile with a workspace `.codenarc` (#1477).
 *
 * Workspace rulesets are interpreted, never evaluated, and their property values are limited to int, long, decimal and
 * boolean literals (#1324), so the bundled profile itself cannot be copied: it sets string and list properties. The
 * documented opt-in is the profile written in that subset. These tests pin that the bundled profile is rejected and
 * why, that the bundled profile's effective rules do not change, that the documented snippet produces the same rules
 * and priorities apart from the two string settings it cannot carry, and that it works through the provider.
 */
class JenkinsProfileOptInTest {
    @TempDir
    lateinit var root: Path

    private fun context(workspace: Path = root, enabled: Boolean = true) = object : WorkspaceContext {
        override val root: Path = workspace
        override fun getConfiguration() = object : DiagnosticConfiguration {
            override val isEnabled = enabled
            override val propertiesFile: String? = null
            override val autoDetectConfig = true
        }
    }

    private fun write(relative: String, text: String, workspace: Path = root): Path {
        val file = workspace.resolve(relative)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
        return file
    }

    @Test
    fun `the bundled Jenkins profile is not a valid workspace ruleset`() {
        val bundled = ClasspathResourceLoader().load(JENKINS_PROFILE_RESOURCE)!!

        val rejected = assertIs<WorkspaceRulesetInterpreter.Result.Rejected>(
            WorkspaceRulesetInterpreter.interpret(bundled),
        )

        assertEquals("property values must be int, long, decimal or boolean literals: script", rejected.reason)
    }

    /**
     * Every string or list setting of the bundled profile is outside the workspace subset on its own, so removing one
     * would not make a copy load. The wildcard class-name pattern is exactly what the subset keeps out (#1324).
     */
    @Test
    fun `each string or list setting of the bundled profile is rejected on its own`() {
        val settings = listOf(
            "CpsCallFromNonCpsMethod { cpsScriptVariableName = 'script' }",
            "CpsCallFromNonCpsMethod { cpsPackages = [] }",
            "CatchException { doNotApplyToClassNames = '*Spec, *Test' }",
            "UnusedVariable { ignoreVariableNames = '_' }",
        )

        for (setting in settings) {
            val result = WorkspaceRulesetInterpreter.interpret("ruleset { $setting }")
            val rejected = assertIs<WorkspaceRulesetInterpreter.Result.Rejected>(result, setting)
            assertTrue(rejected.reason.startsWith("property values must be"), "$setting: ${rejected.reason}")
        }
    }

    /** The bundled profile's effective rules, as CodeNarc loads it; `ClassNotSerializable` stays out (#2718). */
    @Test
    fun `the bundled Jenkins profile keeps its effective rule set`() {
        val rules = bundledProfileRules()

        assertEquals(PROFILE_PRIORITIES, rules.mapValues { (_, rule) -> rule.priority })
        assertTrue("ClassNotSerializable" !in rules, "ClassNotSerializable must stay excluded")
        assertEquals("*Spec, *Test", property(rules.getValue("CatchException"), "doNotApplyToClassNames"))
        assertEquals("_", property(rules.getValue("UnusedVariable"), "ignoreVariableNames"))
        assertEquals("script", property(rules.getValue("CpsCallFromNonCpsMethod"), "cpsScriptVariableName"))
        assertEquals(emptyList<String>(), property(rules.getValue("CpsCallFromNonCpsMethod"), "cpsPackages"))
    }

    /**
     * Compares every readable property of every rule: the documented snippet differs from the bundled profile only in
     * the two string settings it cannot carry. `cpsScriptVariableName` and `cpsPackages` match because the profile
     * sets them to CodeNarc's defaults.
     */
    @Test
    fun `the documented opt-in has the bundled profile's rules except its two string settings`() {
        val bundled = bundledProfileRules().mapValues { (_, rule) -> properties(rule) }
        val documented = documentedOptInRules().mapValues { (_, rule) -> properties(rule) }

        assertEquals(bundled.keys, documented.keys)
        val differences = bundled.keys.associateWith { name ->
            val expected = bundled.getValue(name)
            val actual = documented.getValue(name)
            (expected.keys + actual.keys).filter { expected[it] != actual[it] }
                .associateWith { expected[it] to actual[it] }
        }.filterValues { it.isNotEmpty() }

        assertEquals(
            mapOf(
                "CatchException" to mapOf("doNotApplyToClassNames" to ("*Spec, *Test" to null)),
                "UnusedVariable" to mapOf("ignoreVariableNames" to ("_" to null)),
            ),
            differences,
        )
    }

    @Test
    fun `the documented opt-in activates the Jenkins profile through the provider`(): Unit = runBlocking {
        write(".codenarc", DOCUMENTED_OPT_IN)
        val libraryClass = write(LIBRARY_CLASS, CONTROL)
        val pipeline = write(PIPELINE, CLOSURE_IN_GSTRING)

        val resolution = HierarchicalRulesetResolver().resolveDetailed(context(), libraryClass.toUri())
        val provider = CodeNarcDiagnosticProvider(context())
        val onLibraryClass = codes(provider, libraryClass, CONTROL)
        val onPipeline = codes(provider, pipeline, CLOSURE_IN_GSTRING)

        assertEquals("workspace:.codenarc", resolution.configuration.source, resolution.rejectionReasons.toString())
        assertEquals(emptyMap(), resolution.rejectionReasons)
        assertEquals(listOf("CatchThrowable:4"), onLibraryClass, "Jenkins profile: CatchThrowable alone")
        assertTrue("ClosureInGString:1" in onPipeline, "a CPS rule fires on the Jenkinsfile: $onPipeline")
    }

    /**
     * The two differences the user guide lists are real: under the built-in profile (a detected Jenkins workspace,
     * pipeline files) neither finding is reported, under the documented opt-in both are.
     */
    @Test
    fun `the documented differences from the built-in profile happen as described`(): Unit = runBlocking {
        val optIn = root.resolve("opt-in")
        val detected = root.resolve("detected")
        write(".codenarc", DOCUMENTED_OPT_IN, optIn)
        write("Jenkinsfile", "echo 'x'\n", detected)
        val cases = mapOf(
            "ci/Jenkinsfile" to LIBRARY_VARIABLE,
            "ci/helper.jenkinsfile" to SPEC_CATCHING_EXCEPTION,
        )

        val findings = listOf(detected, optIn).associateWith { workspace ->
            val provider = CodeNarcDiagnosticProvider(context(workspace))
            cases.flatMap { (relative, text) -> codes(provider, write(relative, text, workspace), text) }
        }

        val documentedDifferences = listOf("CatchException:4", "UnusedVariable:0")
        assertEquals(emptyList(), findings.getValue(detected).filter { it in documentedDifferences }, "built-in")
        assertTrue(findings.getValue(optIn).containsAll(documentedDifferences), "opt-in: ${findings[optIn]}")
    }

    /** Without the opt-in, the same workspace is plain Groovy and its sources keep the default profile. */
    @Test
    fun `without the opt-in the workspace keeps the default profile`(): Unit = runBlocking {
        val libraryClass = write(LIBRARY_CLASS, CONTROL)

        val resolution = HierarchicalRulesetResolver().resolveDetailed(context(), libraryClass.toUri())
        val onLibraryClass = codes(CodeNarcDiagnosticProvider(context()), libraryClass, CONTROL)

        assertEquals(DEFAULT_PROFILE, resolution.configuration.source)
        assertTrue("UnusedImport:0" in onLibraryClass, "default profile: $onLibraryClass")
    }

    @Test
    fun `a disabled provider reports nothing with the opt-in present`(): Unit = runBlocking {
        write(".codenarc", DOCUMENTED_OPT_IN)
        val libraryClass = write(LIBRARY_CLASS, CONTROL)

        val disabled = CodeNarcDiagnosticProvider(context(enabled = false))
        val onLibraryClass = codes(disabled, libraryClass, CONTROL)

        assertEquals(emptyList(), onLibraryClass)
    }

    /** Workspace ruleset files keep their precedence: `.codenarc` is read before `codenarc.groovy`. */
    @Test
    fun `the opt-in keeps the workspace ruleset precedence`() {
        write(".codenarc", DOCUMENTED_OPT_IN)
        write("codenarc.groovy", "ruleset { TrailingWhitespace }")
        val libraryClass = write(LIBRARY_CLASS, CONTROL)

        val resolution = HierarchicalRulesetResolver().resolveDetailed(context(), libraryClass.toUri())

        assertEquals("workspace:.codenarc", resolution.configuration.source)
        assertTrue("TrailingWhitespaceRule" !in resolution.configuration.rulesetContent)
    }

    private suspend fun codes(provider: CodeNarcDiagnosticProvider, file: Path, text: String): List<String> =
        provider.analyze(text, file.toUri()).map { "${it.code?.left}:${it.range.start.line}" }.sorted()

    private fun bundledProfileRules(): Map<String, Rule> {
        RuleRegistryInitializer().initializeRuleRegistry()
        return byName(RuleSetUtil.loadRuleSetFile(JENKINS_PROFILE_RESOURCE).rules)
    }

    /** The documented snippet through the workspace interpreter, loaded by CodeNarc as gvy loads it. */
    private fun documentedOptInRules(): Map<String, Rule> {
        val accepted = assertIs<WorkspaceRulesetInterpreter.Result.Accepted>(
            WorkspaceRulesetInterpreter.interpret(DOCUMENTED_OPT_IN),
        )
        return byName(XmlReaderRuleSet(StringReader(accepted.xml)).rules)
    }

    /** CodeNarc's rule sets return an untyped list. */
    private fun byName(rules: List<*>): Map<String, Rule> = rules.filterIsInstance<Rule>().associateBy { it.name }

    /** Every readable property of [rule] as Groovy (and so CodeNarc's configuration) sees it. */
    private fun properties(rule: Rule): Map<String, Any?> = DefaultGroovyMethods.getProperties(rule)
        .mapKeys { (key, _) -> key.toString() }
        .filterKeys { it !in NOT_CONFIGURATION }

    private fun property(rule: Rule, name: String): Any? = properties(rule)[name]

    private companion object {
        /** Not configuration: Groovy's own properties, and `astVisitor`, whose getter builds a new visitor per call. */
        val NOT_CONFIGURATION = setOf("class", "metaClass", "astVisitor")

        const val JENKINS_PROFILE_RESOURCE = "codenarc/rulesets/frameworks/jenkins.groovy"
        const val DEFAULT_PROFILE = "resource:codenarc/rulesets/base/default.groovy"
        const val LIBRARY_CLASS = "src/org/example/Helper.groovy"
        const val PIPELINE = "ci/Jenkinsfile"

        /** Must match the `.codenarc` snippet in `docs/user/jenkins.md` ("CodeNarc for Jenkins files"). */
        val DOCUMENTED_OPT_IN = """
            ruleset {
                ruleset('rulesets/jenkins.xml') {
                    exclude 'ClassNotSerializable'
                    ClosureInGString { priority = 1 }
                    CpsCallFromNonCpsMethod { priority = 1 }
                    ExpressionInCpsMethodNotSerializable { priority = 1 }
                    ForbiddenCallInCpsMethod { priority = 1 }
                    ObjectOverrideOnlyNonCpsMethods { priority = 1 }
                    ParameterOrReturnTypeNotSerializable { priority = 1 }
                }
                CatchException { priority = 2 }
                CatchThrowable { priority = 1 }
                ThrowException { priority = 2 }
                UnusedVariable { priority = 2 }
            }
        """.trimIndent() + "\n"

        val PROFILE_PRIORITIES = mapOf(
            "ParameterOrReturnTypeNotSerializable" to 1,
            "ObjectOverrideOnlyNonCpsMethods" to 1,
            "ForbiddenCallInCpsMethod" to 1,
            "ExpressionInCpsMethodNotSerializable" to 1,
            "CpsCallFromNonCpsMethod" to 1,
            "ClosureInGString" to 1,
            "CatchException" to 2,
            "CatchThrowable" to 1,
            "ThrowException" to 2,
            "UnusedVariable" to 2,
        )

        /**
         * Fires `CatchThrowable`, which both profiles have, and `UnusedImport`, which only the default profile has
         * (the control of [JenkinsCpsRulesFireTest]).
         */
        val CONTROL = """
            import java.util.concurrent.TimeUnit

            try {
                println 'x'
            } catch (Throwable t) {
                println 'y'
            }
        """.trimIndent() + "\n"

        /** A Jenkinsfile that loads a library: `_` exists only to carry the annotation. */
        const val LIBRARY_VARIABLE = "@Library('lib') _\necho 'x'\n"

        /** A Spock-style class catching `Exception`, which the built-in profile exempts by class name. */
        val SPEC_CATCHING_EXCEPTION = """
            class HelperSpec {
                def run() {
                    try {
                        println 'x'
                    } catch (Exception e) {
                        println 'y'
                    }
                }
            }
        """.trimIndent() + "\n"

        /** Reported by `ClosureInGString`, which applies only to files named exactly `Jenkinsfile` (#2257, cause A). */
        const val CLOSURE_IN_GSTRING = "def x = 1\necho \"value \${-> x}\"\n"
    }
}
