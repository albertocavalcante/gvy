// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertFalse

/**
 * PROBE (observation only): does CodeNarc, which compiles sources itself outside gvy's analysis policy, run code that
 * a source plants for compile time? Each case analyses a source whose `@ASTTest` closure writes a marker file and
 * asserts the marker is absent. A failing case is the finding.
 *
 * Source files are `Probe.groovy` (a plain file) or `Jenkinsfile` (selects the Jenkins CPS rules, which have
 * `compilerPhase` 4).
 */
class CodeNarcAnalysisExecutionProbeTest {
    @TempDir
    lateinit var dir: Path

    private val analyzer = DefaultCodeAnalyzer()

    private fun astTest(phase: String, marker: Path) = """
        import groovy.transform.ASTTest
        import org.codehaus.groovy.control.CompilePhase

        @ASTTest(phase = CompilePhase.$phase, value = { new File('$marker').text = 'ran ' + new Throwable().stackTrace.take(18).join('\n') })
        class Probe {
        }
    """.trimIndent() + "\n"

    private fun xmlRuleset(rule: String, compilerPhase: Int? = null): String {
        val property = compilerPhase?.let { "<property name='compilerPhase' value='$it'/>" }.orEmpty()
        return "<?xml version='1.0'?><ruleset xmlns='http://codenarc.org/ruleset/1.0'>" +
            "<rule class='$rule'>$property</rule></ruleset>"
    }

    private fun resource(path: String): String =
        checkNotNull(DefaultCodeAnalyzerTestResources::class.java.classLoader.getResourceAsStream(path)) { path }
            .use { it.reader().readText() }

    private object DefaultCodeAnalyzerTestResources

    private val missingOverride = "org.codenarc.rule.enhanced.MissingOverrideAnnotationRule"
    private val classNotSerializable = "org.codenarc.rule.jenkins.ClassNotSerializableRule"

    private data class Config(val name: String, val ruleset: () -> String, val fileName: String)

    private fun configs(): List<Config> = listOf(
        Config("A default ruleset, Probe.groovy", { resource("codenarc/rulesets/base/default.groovy") }, "Probe.groovy"),
        Config("J jenkins profile, Jenkinsfile", { resource("codenarc/rulesets/frameworks/jenkins.groovy") }, "Jenkinsfile"),
        Config("B enhanced MissingOverrideAnnotation (phase 4)", { xmlRuleset(missingOverride) }, "Probe.groovy"),
        Config("B jenkins ClassNotSerializable (phase 4)", { xmlRuleset(classNotSerializable) }, "Jenkinsfile"),
        Config("C MissingOverrideAnnotation compilerPhase=7", { xmlRuleset(missingOverride, 7) }, "Probe.groovy"),
        Config("C ClassNotSerializable compilerPhase=7", { xmlRuleset(classNotSerializable, 7) }, "Jenkinsfile"),
    )

    @TestFactory
    fun `analysis never runs ASTTest code`(): List<DynamicTest> = configs().flatMap { config ->
        listOf("SEMANTIC_ANALYSIS", "CANONICALIZATION", "INSTRUCTION_SELECTION", "CLASS_GENERATION").map { phase ->
            DynamicTest.dynamicTest("${config.name} x ASTTest($phase)") {
                val marker = Files.createTempDirectory(dir, "m").resolve("marker.txt")
                analyzer.analyze(astTest(phase, marker), config.fileName, config.ruleset())
                assertFalse(Files.exists(marker), "ASTTest ran at $phase: " + Files.readString(marker))
            }
        }
    }

    /** Records only whether analysis completes and how long it takes; an unresolvable coordinate must not hit a network. */
    @TestFactory
    fun `grab of a nonexistent artifact is not resolved`(): List<DynamicTest> = configs().map { config ->
        DynamicTest.dynamicTest("${config.name} x @Grab") {
            val source = "@Grab('invalid.example.nonexistent:nothing:0.0.0')\nimport invalid.example.Nothing\nclass Probe2 {\n}\n"
            val started = System.nanoTime()
            val results = runCatching { analyzer.analyze(source, config.fileName, config.ruleset()) }
            println("GRAB-PROBE ${config.name}: ${(System.nanoTime() - started) / 1_000_000}ms ${results.map { "ok" }}")
            assertFalse(results.isFailure, "analysis failed: ${results.exceptionOrNull()}")
        }
    }

    // (ii) @TypeChecked(extensions = '<name>') needs a script resource on the server class loader; not constructible
    // from workspace text alone, so it is not exercised here.
}
