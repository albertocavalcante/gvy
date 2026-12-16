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

/**
 * Records which of CodeNarc's bundled Jenkins (CPS) rules produce a finding through gvy's real analysis path
 * (`CodeNarcDiagnosticProvider` with the server's resolver, one temporary file, no classpath) for each role a file
 * can have in a Jenkins workspace: a `Jenkinsfile`, a shared library `vars/` script, shared library `src/` code, and
 * an ordinary Groovy script next to them.
 *
 * Every record keeps all diagnostic codes of a file, not only the expected rule, and the profile the provider
 * resolved for it. A control snippet per role fires a rule that every Jenkins-profile file reports and one that only
 * the default profile has, so a disabled provider or a wrong profile fails the test instead of passing as "silent".
 * Why the silent rules are silent is shown, one cause per test, in [JenkinsCpsRuleSilenceTest] (#2257).
 */
class JenkinsCpsRulesFireTest {

    @TempDir
    lateinit var root: Path

    private val context
        get() = object : WorkspaceContext {
            override val root: Path = this@JenkinsCpsRulesFireTest.root
            override fun getConfiguration() = object : DiagnosticConfiguration {
                override val isEnabled = true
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

    /** One snippet per rule, the same as when the rules were first pinned (#2267), so this record stays comparable. */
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
        import java.util.List

        try {
            println 'x'
        } catch (Throwable t) {
            println 'y'
        }
    """.trimIndent() + "\n"

    /** What the provider did with one file: the profile it resolved and every code it reported, as `code:line`. */
    private data class FileRecord(val profile: String, val findings: List<String>)

    /** The control and every snippet, analyzed in turn as the content of the file at [relative]. */
    private fun record(relative: String): Map<String, FileRecord> = runBlocking {
        val resolver = RecordingResolver(HierarchicalRulesetResolver())
        val provider = CodeNarcDiagnosticProvider(context, rulesetResolver = resolver)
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

    @Test
    fun `on a Jenkinsfile four of the seven CPS rules fire`() {
        val expected = jenkinsRecord(
            "ClassNotSerializable" to listOf("ClassNotSerializable:0"),
            "ClosureInGString" to listOf("ClosureInGString:1"),
            // FIXME(#2257): silent because `@NonCPS` does not resolve without the Jenkins classpath, so gvy's
            //   SEMANTIC_ANALYSIS compile fails and every phase-4 rule skips the file. `echo` is also on the rule's
            //   own list of steps that are safe from non-CPS code (C4s), so this snippet is not a positive anyway.
            // See: https://github.com/albertocavalcante/gvy/issues/2257
            "CpsCallFromNonCpsMethod" to emptyList(),
            // FIXME(#2257): silent because the rule checks declared types only, and `def s` is dynamic. The unused
            //   variable is the only finding.
            // See: https://github.com/albertocavalcante/gvy/issues/2257
            "ExpressionInCpsMethodNotSerializable" to listOf("UnusedVariable:1"),
            // FIXME(#2257): silent because the rule checks static receiver types only, and an untyped `list` is
            //   dynamic.
            // See: https://github.com/albertocavalcante/gvy/issues/2257
            "ForbiddenCallInCpsMethod" to emptyList(),
            "ObjectOverrideOnlyNonCpsMethods" to listOf("ObjectOverrideOnlyNonCpsMethods:1"),
            "ParameterOrReturnTypeNotSerializable" to listOf("ParameterOrReturnTypeNotSerializable:0"),
        )

        assertEquals(expected, record(JENKINSFILE))
    }

    // FIXME(#2257): none of the seven rules fires on shared library code. Every bundled Jenkins rule ships with
    //   `applyToFileNames = 'Jenkinsfile'`, which gvy's Jenkins profile does not override, so CodeNarc skips any file
    //   not named exactly `Jenkinsfile` (also `Jenkinsfile.prod` or `deploy.jenkinsfile`), although the resolver gives
    //   it the Jenkins profile. Only the profile's own rules report, here one unused variable.
    // See: https://github.com/albertocavalcante/gvy/issues/2257
    private val onSharedLibraryCode = jenkinsRecord(
        "ClassNotSerializable" to emptyList(),
        "ClosureInGString" to emptyList(),
        "CpsCallFromNonCpsMethod" to emptyList(),
        "ExpressionInCpsMethodNotSerializable" to listOf("UnusedVariable:1"),
        "ForbiddenCallInCpsMethod" to emptyList(),
        "ObjectOverrideOnlyNonCpsMethods" to emptyList(),
        "ParameterOrReturnTypeNotSerializable" to emptyList(),
    )

    @Test
    fun `on a shared library vars script none of the seven CPS rules fire`() {
        assertEquals(onSharedLibraryCode, record(VARS_SCRIPT))
    }

    @Test
    fun `on shared library src code none of the seven CPS rules fire`() {
        assertEquals(onSharedLibraryCode, record(LIBRARY_CLASS))
    }

    /** Only the profile and the control are pinned here: the default profile's style findings are not under test. */
    @Test
    fun `an ordinary script next to them gets the default profile and no CPS rule`() {
        val record = record(PLAIN_SCRIPT)
        val cpsFindings = record.values
            .flatMap { it.findings }
            .filter { it.substringBefore(':') in snippets.keys }

        assertEquals(setOf(DEFAULT_PROFILE), record.values.map { it.profile }.toSet())
        assertEquals(
            listOf("CatchThrowable:4", "UnnecessaryGroovyImport:0", "UnusedImport:0"),
            record.getValue("control").findings,
        )
        assertEquals(emptyList(), cpsFindings, "the default profile has none of the Jenkins rules")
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
