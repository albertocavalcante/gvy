// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.gvy.diagnostics.api.DiagnosticConfiguration
import com.github.albertocavalcante.gvy.diagnostics.api.WorkspaceContext
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Records which of CodeNarc's bundled Jenkins (CPS) rules (all but `ClassNotSerializable`, which the profile
 * excludes) produce a finding through gvy's real analysis path (`CodeNarcDiagnosticProvider` with the server's
 * resolver, one temporary file, no classpath) for each role a file
 * can have in a Jenkins workspace: a `Jenkinsfile`, a shared library `vars/` script, shared library `src/` code, and
 * an ordinary Groovy script next to them.
 *
 * Every record keeps all diagnostic codes of a file, not only the expected rule, and the profile the provider
 * resolved for it. A control snippet per role fires a rule that every Jenkins-profile file reports and one that only
 * the default profile has, so a disabled provider or a wrong profile does not reproduce the record; the last two tests
 * check exactly that. Why the silent rules are silent is shown per cause in [JenkinsCpsRuleSilenceTest] (#2257).
 */
class JenkinsCpsRulesFireTest {

    @TempDir
    lateinit var root: Path

    private fun contextWith(providerEnabled: Boolean) = object : WorkspaceContext {
        override val root: Path = this@JenkinsCpsRulesFireTest.root
        override fun getConfiguration() = object : DiagnosticConfiguration {
            override val isEnabled = providerEnabled
            override val propertiesFile: String? = null
            override val autoDetectConfig = true
        }
    }

    /** A pipeline repository that is also a shared library, with an ordinary script beside it. */
    @BeforeEach
    fun createWorkspace() {
        for (role in listOf(JENKINSFILE, VARS_SCRIPT, LIBRARY_CLASS, PLAIN_SCRIPT)) {
            write(role, "// placeholder\n")
        }
    }

    /**
     * One snippet per rule, the same as when the rules were first pinned (#2267), so this record stays comparable. The
     * `ClassNotSerializable` snippet is kept on purpose: it must stay silent in every role (#2718).
     */
    private val snippets = linkedMapOf(
        "ClassNotSerializable" to "class Helper {\n    String name\n}\n",
        "ClosureInGString" to "def x = 1\necho \"value \${-> x}\"\n",
        "CpsCallFromNonCpsMethod" to "@NonCPS\ndef f(script) {\n    script.echo('x')\n}\n",
        "ExpressionInCpsMethodNotSerializable" to "def run() {\n    def s = new Scanner('x')\n    echo 'a'\n}\n",
        "ForbiddenCallInCpsMethod" to "def f(list) {\n    list.sort { a, b -> a <=> b }\n}\n",
        "ObjectOverrideOnlyNonCpsMethods" to "class Foo implements Serializable {\n    String toString() { 'x' }\n}\n",
        "ParameterOrReturnTypeNotSerializable" to "void f(Thread t) {\n}\n",
    )

    /**
     * Fires `CatchThrowable`, which both profiles have, and `UnusedImport`, which only the default profile has: a
     * Jenkins-profile file reports exactly the first, a default-profile file both, a disabled provider neither.
     */
    private val control = """
        import java.util.concurrent.TimeUnit

        try {
            println 'x'
        } catch (Throwable t) {
            println 'y'
        }
    """.trimIndent() + "\n"

    /** What the provider did with one file: the profile it resolved and every code it reported, as `code:line`. */
    private data class FileRecord(val profile: String, val findings: List<String>)

    /** The control and every snippet, analyzed in turn as the content of the file at [relative]. */
    private fun record(
        relative: String,
        rulesetResolver: DetailedRulesetResolver = HierarchicalRulesetResolver(),
        providerEnabled: Boolean = true,
    ): Map<String, FileRecord> = runBlocking {
        val resolver = RecordingResolver(rulesetResolver)
        val provider = CodeNarcDiagnosticProvider(contextWith(providerEnabled), rulesetResolver = resolver)
        val cases = linkedMapOf("control" to control) + snippets
        cases.mapValues { (_, code) ->
            val uri = write(relative, code).toUri()
            val findings = provider.analyze(code, uri)
                .map { "${it.code?.left}:${it.range.start.line}" }
                .sorted()
            FileRecord(profile = resolver.profileOf(uri), findings = findings)
        }
    }

    private fun write(relative: String, code: String): Path =
        root.resolve(relative).also { it.parent.createDirectories() }.apply { writeText(code) }

    private val onJenkinsfile = jenkinsRecord(
        // Absent from the profile since #2718 (CPS makes classes Serializable itself, kb C3), so it stays silent.
        "ClassNotSerializable" to emptyList(),
        "ClosureInGString" to listOf("ClosureInGString:1"),
        // FIXME(#2257): silent because `@NonCPS` does not resolve without the Jenkins classpath, so gvy's
        //   SEMANTIC_ANALYSIS compile fails and every phase-4 rule skips the file (cause B). The rule also exempts
        //   `echo` by design; the kb treats `echo` from non-CPS as silent until L2 decides (limitation; decision in
        //   P1b).
        // The one finding is the hint that rules were skipped (#2749), not the rule itself.
        // See: https://github.com/albertocavalcante/gvy/issues/2257
        "CpsCallFromNonCpsMethod" to listOf("CodeNarcRulesSkipped:0"),
        // FIXME(#2257): silent because the rule reads the declared AST type, and `def s` is dynamic; the unused
        //   variable is the only finding (limitation; decision in P1b).
        // See: https://github.com/albertocavalcante/gvy/issues/2257
        "ExpressionInCpsMethodNotSerializable" to listOf("UnusedVariable:1"),
        // FIXME(#2257): silent because the rule checks static receiver types only, and an untyped `list` is dynamic
        //   (limitation; decision in P1b).
        // See: https://github.com/albertocavalcante/gvy/issues/2257
        "ForbiddenCallInCpsMethod" to emptyList(),
        "ObjectOverrideOnlyNonCpsMethods" to listOf("ObjectOverrideOnlyNonCpsMethods:1"),
        "ParameterOrReturnTypeNotSerializable" to listOf("ParameterOrReturnTypeNotSerializable:0"),
    )

    // FIXME(#2257): none of the six remaining rules fires on a Jenkins-profile file not named exactly `Jenkinsfile`.
    //   Every bundled Jenkins rule ships with `applyToFileNames = 'Jenkinsfile'`, which gvy's Jenkins profile does
    //   not override, so CodeNarc skips shared library code and pipeline files such as `Jenkinsfile.prod`, although
    //   the resolver gives them the Jenkins profile (cause A). Only the profile's own rules report, here one unused
    //   variable.
    // See: https://github.com/albertocavalcante/gvy/issues/2257
    private val silentUnderJenkinsProfile = jenkinsRecord(
        "ClassNotSerializable" to emptyList(),
        "ClosureInGString" to emptyList(),
        "CpsCallFromNonCpsMethod" to emptyList(),
        "ExpressionInCpsMethodNotSerializable" to listOf("UnusedVariable:1"),
        "ForbiddenCallInCpsMethod" to emptyList(),
        "ObjectOverrideOnlyNonCpsMethods" to emptyList(),
        "ParameterOrReturnTypeNotSerializable" to emptyList(),
    )

    @Test
    fun `on a Jenkinsfile three of the six CPS rules fire`() {
        assertEquals(onJenkinsfile, record(JENKINSFILE))
    }

    @Test
    fun `on a shared library vars script none of the six CPS rules fire`() {
        assertEquals(silentUnderJenkinsProfile, record(VARS_SCRIPT))
    }

    @Test
    fun `on shared library src code none of the six CPS rules fire`() {
        assertEquals(silentUnderJenkinsProfile, record(LIBRARY_CLASS))
    }

    @Test
    fun `on pipeline files not named exactly Jenkinsfile none of the six CPS rules fire`() {
        val withPipelinePattern = HierarchicalRulesetResolver(isJenkinsPipelineFile = { it.path.endsWith(".pipeline") })

        assertEquals(silentUnderJenkinsProfile, record("Jenkinsfile.prod"), "built-in name pattern")
        assertEquals(silentUnderJenkinsProfile, record("deploy.jenkinsfile"), "built-in name pattern")
        assertEquals(
            silentUnderJenkinsProfile,
            record("ci/deploy.pipeline", withPipelinePattern),
            "configured jenkins.filePatterns",
        )
    }

    /** Only the profile and what the control needs are pinned: the default profile's other findings are not. */
    @Test
    fun `an ordinary script next to them gets the default profile and no CPS rule`() {
        val record = record(PLAIN_SCRIPT)
        val controlFindings = record.getValue("control").findings
        val cpsFindings = record.values
            .flatMap { it.findings }
            .filter { it.substringBefore(':') in snippets.keys }

        assertEquals(setOf(DEFAULT_PROFILE), record.values.map { it.profile }.toSet())
        assertTrue(
            controlFindings.containsAll(listOf("CatchThrowable:4", "UnusedImport:0")),
            "control findings: $controlFindings",
        )
        assertEquals(emptyList(), cpsFindings, "the default profile has none of the Jenkins rules")
    }

    /** #2718: a class holding data is not a finding in any Jenkins role; the default profile never had the rule. */
    @Test
    fun `a plain class is not reported in a Jenkinsfile or a vars script`() {
        for (role in listOf(JENKINSFILE, VARS_SCRIPT, LIBRARY_CLASS)) {
            assertEquals(emptyList(), record(role).getValue("ClassNotSerializable").findings, role)
        }
        assertEquals(JENKINS_PROFILE, record(VARS_SCRIPT).getValue("ClassNotSerializable").profile)
    }

    /** A provider that is disabled reports nothing, so its record cannot pass for a silent rule. */
    @Test
    fun `a disabled provider does not reproduce the recorded results`() {
        val disabled = record(JENKINSFILE, providerEnabled = false)

        assertNotEquals(onJenkinsfile, disabled)
        assertNotEquals(silentUnderJenkinsProfile, record(VARS_SCRIPT, providerEnabled = false))
        assertEquals(emptyList(), disabled.getValue("control").findings)
    }

    /** A resolver that gives the Jenkins roles the default profile changes both their profile and their control. */
    @Test
    fun `the default profile on Jenkins files does not reproduce the recorded results`() {
        val defaultEverywhere = {
            HierarchicalRulesetResolver(
                projectTypeDetector = object : ProjectTypeDetector {
                    override fun detect(workspaceRoot: Path): ProjectType = ProjectType.PlainGroovy
                },
                isJenkinsPipelineFile = { false },
            )
        }

        val jenkinsfile = record(JENKINSFILE, defaultEverywhere())
        val varsScript = record(VARS_SCRIPT, defaultEverywhere())
        val libraryClass = record(LIBRARY_CLASS, defaultEverywhere())

        assertNotEquals(onJenkinsfile, jenkinsfile)
        assertNotEquals(silentUnderJenkinsProfile, varsScript)
        assertNotEquals(silentUnderJenkinsProfile, libraryClass)
        for (record in listOf(jenkinsfile, varsScript, libraryClass)) {
            assertTrue("UnusedImport:0" in record.getValue("control").findings, "control: ${record["control"]}")
        }
    }

    /** The record of a Jenkins-profile file: its control fires `CatchThrowable` alone, then [findingsByRule]. */
    private fun jenkinsRecord(vararg findingsByRule: Pair<String, List<String>>): Map<String, FileRecord> {
        val records = linkedMapOf("control" to FileRecord(JENKINS_PROFILE, listOf("CatchThrowable:4")))
        for ((rule, findings) in findingsByRule) {
            records[rule] = FileRecord(JENKINS_PROFILE, findings)
        }
        return records
    }

    /** Remembers the profile each file was given by the resolver the provider itself used. */
    private class RecordingResolver(private val delegate: DetailedRulesetResolver) : DetailedRulesetResolver {
        private val profiles = mutableMapOf<URI, String>()

        fun profileOf(file: URI): String = profiles[file] ?: "not resolved"

        override fun resolve(context: WorkspaceContext): RulesetConfiguration = delegate.resolve(context)

        override fun resolve(context: WorkspaceContext, file: URI?): RulesetConfiguration =
            resolveDetailed(context, file).configuration

        override fun resolveDetailed(context: WorkspaceContext, file: URI?): RulesetResolution {
            val resolution = delegate.resolveDetailed(context, file)
            if (file != null) profiles[file] = resolution.configuration.source
            return resolution
        }
    }

    private companion object {
        const val JENKINSFILE = "Jenkinsfile"
        const val VARS_SCRIPT = "vars/buildPlugin.groovy"
        const val LIBRARY_CLASS = "src/org/example/Helper.groovy"
        const val PLAIN_SCRIPT = "scripts/tool.groovy"

        const val JENKINS_PROFILE = "resource:codenarc/rulesets/frameworks/jenkins.groovy"
        const val DEFAULT_PROFILE = "resource:codenarc/rulesets/base/default.groovy"
    }
}
