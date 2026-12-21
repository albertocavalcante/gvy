// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.gvy.diagnostics.api.DiagnosticConfiguration
import com.github.albertocavalcante.gvy.diagnostics.api.WorkspaceContext
import com.github.albertocavalcante.gvy.jenkins.JenkinsConfiguration
import kotlinx.coroutines.runBlocking
import org.codenarc.rule.AbstractRule
import org.codenarc.ruleregistry.RuleRegistryInitializer
import org.codenarc.ruleset.RuleSetUtil
import org.codenarc.source.SourceCode
import org.eclipse.lsp4j.Diagnostic
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Records which of CodeNarc's bundled Jenkins (CPS) rules (all but `ClassNotSerializable`, which the profile
 * excludes) produce a finding through gvy's real analysis path (`CodeNarcDiagnosticProvider` with the resolver as the
 * server builds it, Jenkins' default imports included, one temporary file, no plugin classes) for each role a file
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
        rulesetResolver: DetailedRulesetResolver = serverRulesetResolver(root),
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
        // `@NonCPS` resolves since #2257 cause B (Jenkins' default imports and the server's own declaration of the
        // annotation), so the file compiles and no rule is skipped. The rule still stays silent here because it exempts
        // `echo` by design; the kb treats `echo` from non-CPS as silent until L2 decides (limitation; decision in P1b).
        // A step it does not exempt fires (`a NonCPS method no longer silences the semantic rules on a Jenkinsfile`).
        // See: https://github.com/albertocavalcante/gvy/issues/2257
        "CpsCallFromNonCpsMethod" to emptyList(),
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

    /**
     * The record of every other Jenkins-profile file: shared library code, and pipeline files not named exactly
     * `Jenkinsfile`. The profile clears CodeNarc's `applyToFileNames = 'Jenkinsfile'` for five rules, so they report
     * as on a Jenkinsfile (#2257, cause A). `ParameterOrReturnTypeNotSerializable` keeps the filter on purpose: on
     * shared library code its findings were all false positives (`Script`-typed parameters; see `jenkins.groovy`).
     */
    private val onOtherJenkinsProfileFiles = onJenkinsfile + jenkinsRecord(
        "ParameterOrReturnTypeNotSerializable" to emptyList(),
    )

    @Test
    fun `on a Jenkinsfile three of the six CPS rules fire`() {
        assertEquals(onJenkinsfile, record(JENKINSFILE))
    }

    @Test
    fun `on a shared library vars script five CPS rules fire as on a Jenkinsfile`() {
        assertEquals(onOtherJenkinsProfileFiles, record(VARS_SCRIPT))
    }

    @Test
    fun `on shared library src code five CPS rules fire as on a Jenkinsfile`() {
        assertEquals(onOtherJenkinsProfileFiles, record(LIBRARY_CLASS))
    }

    @Test
    fun `on pipeline files not named exactly Jenkinsfile five CPS rules fire as on a Jenkinsfile`() {
        val withPipelinePattern = serverRulesetResolver(root, PIPELINE_PATTERNS)

        assertEquals(onOtherJenkinsProfileFiles, record("Jenkinsfile.prod"), "built-in name pattern")
        assertEquals(onOtherJenkinsProfileFiles, record("deploy.jenkinsfile"), "built-in name pattern")
        assertEquals(
            onOtherJenkinsProfileFiles,
            record("ci/deploy.pipeline", withPipelinePattern),
            "configured jenkins.filePatterns",
        )
    }

    /** Every widened rule, on the file that fires all of them, in each role other than `Jenkinsfile`. */
    @Test
    fun `every rule but ParameterOrReturnTypeNotSerializable fires on each other Jenkins-profile file`() {
        val withPipelinePattern = serverRulesetResolver(root, PIPELINE_PATTERNS)
        val roles = mapOf(
            VARS_SCRIPT to serverRulesetResolver(root),
            LIBRARY_CLASS to serverRulesetResolver(root),
            "Jenkinsfile.prod" to serverRulesetResolver(root),
            "deploy.jenkinsfile" to serverRulesetResolver(root),
            "ci/deploy.pipeline" to withPipelinePattern,
        )

        val firedByRole = roles.mapValues { (role, resolver) -> codes(role, ALL_KEPT_FIRE, resolver) }

        assertEquals(roles.mapValues { ALL_FILES_RULES + "UnusedVariable" }, firedByRole)
        assertEquals(CPS_RULES + "UnusedVariable", codes(JENKINSFILE, ALL_KEPT_FIRE), "the Jenkinsfile control")
    }

    /**
     * JenkinsPipelineUnit tests (a root `test/` directory, or a Gradle or Maven `src/test` source set) run on an
     * ordinary JVM, not under CPS, so they keep the workspace's build-type profile and none of the CPS rules runs on
     * them, even on code that fires every rule in a `vars/` script.
     */
    @Test
    fun `JenkinsPipelineUnit tests get neither the Jenkins profile nor the CPS rules`() {
        val testFiles = listOf(
            "test/groovy/BuildPluginTest.groovy",
            "test/BuildPluginTest.groovy",
            "src/test/groovy/BuildPluginTest.groovy",
        )

        for (testFile in testFiles) {
            val resolver = RecordingResolver(serverRulesetResolver(root))
            val cpsFindings = codes(testFile, ALL_KEPT_FIRE, resolver).filter { it in CPS_RULES }
            val uri = root.resolve(testFile).toUri()

            assertEquals(DEFAULT_PROFILE, resolver.profileOf(uri), testFile)
            assertEquals(AnalysisCompileProfile.PlainGroovy, resolver.compileProfileOf(uri), testFile)
            assertEquals(emptyList(), cpsFindings, testFile)
        }
        assertEquals(ALL_FILES_RULES, codes(VARS_SCRIPT, ALL_KEPT_FIRE).filter { it in CPS_RULES }, "the vars control")
    }

    /**
     * The server's predicate matches its default glob for `vars` scripts relative to the workspace folder (#2778), and
     * the resolver takes `vars/` and `src/` only at the root of a shared library: a `vars` folder nested in a test
     * tree or a Gradle source set is ordinary Groovy, with neither the Jenkins profile nor the CPS rules. A root
     * `vars/` script and `Jenkinsfile.prod` get both.
     */
    @Test
    fun `only root vars scripts and pipeline files get the CPS rules, not nested vars folders`() {
        val isPipelineFile = serverJenkinsPipelineFile(root)
        val roles = mapOf(
            "test/vars/deployTest.groovy" to false,
            "src/main/groovy/com/acme/vars/Settings.groovy" to false,
            "vars/x.groovy" to true,
            "Jenkinsfile.prod" to true,
        )

        for ((role, jenkins) in roles) {
            val resolver = RecordingResolver(serverRulesetResolver(root))
            val cpsFindings = codes(role, ALL_KEPT_FIRE, resolver).filter { it in CPS_RULES }
            val uri = root.resolve(role).toUri()

            assertEquals(jenkins, isPipelineFile(uri), "server predicate: $role")
            assertEquals(if (jenkins) JENKINS_PROFILE else DEFAULT_PROFILE, resolver.profileOf(uri), role)
            assertEquals(if (jenkins) ALL_FILES_RULES else emptyList(), cpsFindings, role)
        }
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
        assertNotEquals(onOtherJenkinsProfileFiles, record(VARS_SCRIPT, providerEnabled = false))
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
        assertNotEquals(onOtherJenkinsProfileFiles, varsScript)
        assertNotEquals(onOtherJenkinsProfileFiles, libraryClass)
        for (record in listOf(jenkinsfile, varsScript, libraryClass)) {
            assertTrue("UnusedImport:0" in record.getValue("control").findings, "control: ${record["control"]}")
        }
    }

    /** Every diagnostic code the server's provider reports for [code] as the file at [relative], sorted. */
    private fun codes(
        relative: String,
        code: String,
        resolver: DetailedRulesetResolver = serverRulesetResolver(root),
    ): List<String> = analyze(relative, code, resolver).mapNotNull { it.code?.left }.sorted()

    /** What the provider reports for [code] as the file at [relative]. */
    private fun analyze(
        relative: String,
        code: String,
        resolver: DetailedRulesetResolver = serverRulesetResolver(root),
    ): List<Diagnostic> = runBlocking {
        val provider = CodeNarcDiagnosticProvider(contextWith(providerEnabled = true), rulesetResolver = resolver)
        provider.analyze(code, write(relative, code).toUri())
    }

    /** #2257 cause B: the semantic rules run on a Jenkinsfile with a `@NonCPS` method, and no rule is skipped. */
    @Test
    fun `a NonCPS method no longer silences the semantic rules on a Jenkinsfile`() {
        val nonCpsCallingSh = "@NonCPS\ndef f(script) {\n    script.sh('x')\n}\n"
        val withEveryRule = "@NonCPS\ndef helper() {}\n\n" + ALL_KEPT_FIRE

        assertEquals(listOf("CpsCallFromNonCpsMethod"), codes(JENKINSFILE, nonCpsCallingSh))
        assertEquals(CPS_RULES + "UnusedVariable", codes(JENKINSFILE, withEveryRule))
    }

    @Test
    fun `a Jenkinsfile with workspace rules still runs semantic Jenkins rules`() {
        write(".codenarc", "ruleset { CpsCallFromNonCpsMethod }")
        val nonCpsCallingSh = "@NonCPS\ndef f(script) {\n    script.sh('x')\n}\n"
        val resolver = RecordingResolver(serverRulesetResolver(root))

        assertEquals(listOf("CpsCallFromNonCpsMethod"), codes(JENKINSFILE, nonCpsCallingSh, resolver))
        assertEquals("workspace:.codenarc", resolver.profileOf(root.resolve(JENKINSFILE).toUri()))
        assertEquals(SERVER_JENKINS_COMPILE, resolver.compileProfileOf(root.resolve(JENKINSFILE).toUri()))
    }

    @Test
    fun `the documented workspace opt-in compiles NonCPS in libraries without vars`() {
        Files.delete(root.resolve(VARS_SCRIPT))
        Files.delete(root.resolve("vars"))
        Files.delete(root.resolve(JENKINSFILE))
        write(
            ".codenarc",
            """
            ruleset {
                ruleset('rulesets/jenkins.xml') { exclude 'ClassNotSerializable' }
                CatchThrowable { priority = 1 }
            }
            """.trimIndent(),
        )
        val code = control + "\n@NonCPS\ndef f(script) {\n    script.sh('x')\n}\n"
        val resolver = RecordingResolver(serverRulesetResolver(root))

        // The upstream CPS rules retain their Jenkinsfile filename filter; the ordinary rule is a liveness control.
        assertEquals(listOf("CatchThrowable"), codes(LIBRARY_CLASS, code, resolver))
        assertEquals("workspace:.codenarc", resolver.profileOf(root.resolve(LIBRARY_CLASS).toUri()))
        assertEquals(SERVER_JENKINS_COMPILE, resolver.compileProfileOf(root.resolve(LIBRARY_CLASS).toUri()))
    }

    @Test
    fun `an explicit NonCPS import resolves too`() {
        val explicit = "import com.cloudbees.groovy.cps.NonCPS\n\n@NonCPS\ndef f(script) {\n    script.sh('x')\n}\n"

        assertEquals(listOf("CpsCallFromNonCpsMethod"), codes(JENKINSFILE, explicit))
        // Without the default imports, the explicit import alone finds the server's declaration.
        assertEquals(listOf("CpsCallFromNonCpsMethod"), codes(JENKINSFILE, explicit, HierarchicalRulesetResolver()))
    }

    /** `@Library('lib') _` compiles: the annotation resolves through Jenkins' default import and `_` is a variable. */
    @Test
    fun `a shared library line does not hide a real violation`() {
        val withLibrary = "@Library('lib') _\n\nvoid f(Thread t) {\n}\n"

        val findings = analyze(JENKINSFILE, withLibrary).map { "${it.code?.left}:${it.range.start.line}" }

        assertEquals(listOf("ParameterOrReturnTypeNotSerializable:2"), findings)
    }

    /**
     * A file without the Jenkins profile is compiled as before: no Jenkins import and no Pipeline annotation, so
     * `@NonCPS` does not resolve. The default profile has no rule that needs a later-phase AST, so nothing is skipped
     * there; with such a rule (the Jenkins rules, unfiltered, standing in for any of them) the hint names `NonCPS`.
     */
    @Test
    fun `an ordinary script with NonCPS gets no Jenkins names and keeps the skip hint`() {
        val code = "@NonCPS\ndef helper() {}\n"
        val server = RecordingResolver(serverRulesetResolver(root))
        val withAstRules = RecordingResolver(WithRuleset(serverRulesetResolver(root), unfilteredJenkinsRules()))

        val onDefaultProfile = analyze(PLAIN_SCRIPT, code, server)
        val hint = analyze(PLAIN_SCRIPT, code, withAstRules).single { it.code?.left == SkippedRulesReport.CODE }

        val uri = root.resolve(PLAIN_SCRIPT).toUri()
        assertEquals(DEFAULT_PROFILE, server.profileOf(uri))
        assertEquals(AnalysisCompileProfile.PlainGroovy, server.compileProfileOf(uri))
        assertEquals(AnalysisCompileProfile.PlainGroovy, withAstRules.compileProfileOf(uri))
        assertEquals(emptyList(), laterPhaseRules(DEFAULT_PROFILE.removePrefix("resource:")))
        assertTrue(onDefaultProfile.none { it.code?.left == SkippedRulesReport.CODE }, "$onDefaultProfile")
        assertTrue("gvy's analysis cannot see class NonCPS" in hint.message, hint.message)
    }

    /** The rules of the ruleset resource [path] that ask for an AST past CodeNarc's default phase. */
    private fun laterPhaseRules(path: String): List<String> {
        RuleRegistryInitializer().initializeRuleRegistry()
        return RuleSetUtil.loadRuleSetFile(path).rules.map { it as AbstractRule }
            .filter { it.compilerPhase != SourceCode.DEFAULT_COMPILER_PHASE }
            .map { it.name }
    }

    private fun unfilteredJenkinsRules() = buildString {
        appendLine("ruleset {")
        appendLine("    ruleset('rulesets/jenkins.xml') {")
        CPS_RULES.forEach { rule -> appendLine("        $rule { applyToFileNames = '' }") }
        appendLine("    }")
        appendLine("}")
    }

    /** Resolves as [delegate] does, profile and compile included, but with [rulesetContent] as the rules. */
    private class WithRuleset(private val delegate: DetailedRulesetResolver, private val rulesetContent: String) :
        DetailedRulesetResolver {
        override fun resolve(context: WorkspaceContext): RulesetConfiguration = resolve(context, null)

        override fun resolve(context: WorkspaceContext, file: URI?): RulesetConfiguration =
            resolveDetailed(context, file).configuration

        override fun resolveDetailed(context: WorkspaceContext, file: URI?): RulesetResolution {
            val resolution = delegate.resolveDetailed(context, file)
            return resolution.copy(configuration = resolution.configuration.copy(rulesetContent = rulesetContent))
        }
    }

    // FIXME(#2751): a Jenkinsfile that names a plugin or core class still skips every semantic rule, because the
    //   CodeNarc compile has no plugin classes: the star import `hudson.model.*` makes the name visible but supplies
    //   no class. The hint names the class. This pins the remaining gap after #2257 cause B.
    // See: https://github.com/albertocavalcante/gvy/issues/2751
    @Test
    fun `a Jenkinsfile naming a plugin class still skips with a hint naming it`() {
        val nonCpsCallingSh = "@NonCPS\ndef f(script) {\n    script.sh('x')\n}\n"
        val withResult = nonCpsCallingSh + "\nResult r = Result.SUCCESS\necho r.toString()\n"

        val diagnostics = analyze(JENKINSFILE, withResult)
        val hint = diagnostics.single { it.code?.left == SkippedRulesReport.CODE }

        assertEquals(
            listOf(SkippedRulesReport.CODE),
            diagnostics.map { it.code?.left },
            "CpsCallFromNonCpsMethod skipped",
        )
        assertTrue("gvy's analysis cannot see class Result" in hint.message, hint.message)
        assertEquals(5, hint.range.start.line)
    }

    // FIXME(#2768): a vars script that imports a class of its own library still skips every semantic rule, because the
    //   CodeNarc compile sees one file and no library classes. Since the rules apply to shared library code (#2257,
    //   cause A), such a file gets one hint naming the class and the widened rules that skipped it; before, the rules
    //   did not apply and nothing was said. This pins that gap.
    // See: https://github.com/albertocavalcante/gvy/issues/2768
    @Test
    fun `a vars script importing its own library class skips with a hint naming the class`() {
        val importing = "import org.example.Helper\n\ndef call() {\n    new Helper()\n}\n"

        val diagnostics = analyze(VARS_SCRIPT, importing)
        val hint = diagnostics.single { it.code?.left == SkippedRulesReport.CODE }

        assertEquals(listOf(SkippedRulesReport.CODE), diagnostics.map { it.code?.left })
        assertTrue("gvy's analysis cannot see class org.example.Helper" in hint.message, hint.message)
        assertTrue("the file itself may be fine" in hint.message, hint.message)
        val semanticAllFilesRules = ALL_FILES_RULES - "ClosureInGString"
        assertTrue(semanticAllFilesRules.all { it in hint.message }, hint.message)
        assertTrue(JENKINSFILE_ONLY_RULES.none { it in hint.message }, hint.message)
    }

    /** The record of a Jenkins-profile file: its control fires `CatchThrowable` alone, then [findingsByRule]. */
    private fun jenkinsRecord(vararg findingsByRule: Pair<String, List<String>>): Map<String, FileRecord> {
        val records = linkedMapOf("control" to FileRecord(JENKINS_PROFILE, listOf("CatchThrowable:4")))
        for ((rule, findings) in findingsByRule) {
            records[rule] = FileRecord(JENKINS_PROFILE, findings)
        }
        return records
    }

    /** Remembers the profile and compile each file was given by the resolver the provider itself used. */
    private class RecordingResolver(private val delegate: DetailedRulesetResolver) : DetailedRulesetResolver {
        private val profiles = mutableMapOf<URI, String>()
        private val compileProfiles = mutableMapOf<URI, AnalysisCompileProfile>()

        fun profileOf(file: URI): String = profiles[file] ?: "not resolved"

        fun compileProfileOf(file: URI): AnalysisCompileProfile? = compileProfiles[file]

        override fun resolve(context: WorkspaceContext): RulesetConfiguration = delegate.resolve(context)

        override fun resolve(context: WorkspaceContext, file: URI?): RulesetConfiguration =
            resolveDetailed(context, file).configuration

        override fun resolveDetailed(context: WorkspaceContext, file: URI?): RulesetResolution {
            val resolution = delegate.resolveDetailed(context, file)
            if (file != null) {
                profiles[file] = resolution.configuration.source
                compileProfiles[file] = resolution.configuration.compileProfile
            }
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

        /** `jenkins.filePatterns` as a user extends it: the defaults plus a pattern relative to the workspace. */
        val PIPELINE_PATTERNS = JenkinsConfiguration.DEFAULT_FILE_PATTERNS + "ci/*.pipeline"
    }
}
