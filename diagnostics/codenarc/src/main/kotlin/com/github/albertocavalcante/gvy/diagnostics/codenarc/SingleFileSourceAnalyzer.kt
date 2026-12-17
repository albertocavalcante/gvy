// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import org.codenarc.analyzer.AbstractSourceAnalyzer
import org.codenarc.results.DirectoryResults
import org.codenarc.results.FileResults
import org.codenarc.results.Results
import org.codenarc.rule.Rule
import org.codenarc.rule.Violation
import org.codenarc.ruleset.RuleSet
import org.codenarc.source.SourceCode
import org.codenarc.source.SourceFile
import java.net.URI
import java.nio.file.Path

/**
 * Keeps SDK rule semantics and file results while allowing engine failures to propagate (#1740).
 *
 * Runs CodeNarc's per-rule loop itself instead of `collectViolations`: rules that want an AST past the default phase
 * get an [AnalysisPhaseSource], compiled by gvy under its analysis policy, not CodeNarc's decorator, whose compile
 * would run the AST transforms of the linted text. The per-phase sources are closed once all rules ran.
 */
internal class SingleFileSourceAnalyzer(
    private val baseDirectory: Path,
    private val fileName: String,
    /** How the later-phase rules' compile is set up for this file; the resolver picks it with the file's profile. */
    private val compileProfile: AnalysisCompileProfile = AnalysisCompileProfile.PlainGroovy,
) : AbstractSourceAnalyzer() {
    /** Rules that skipped the file because it does not compile for analysis; set by [analyze], null if none did. */
    var skippedRules: SkippedRulesReport? = null
        private set

    override fun analyze(ruleSet: RuleSet): Results {
        val path = baseDirectory.resolve(fileName)
        val source = SourceFile(path.toFile())
        val file = FileResults(fileName, violationsOf(source, ruleSet, path.toUri()), source)
        // Match the SDK's relative result paths and outer container.
        val directory = DirectoryResults("").apply { addFileResultRecursive(file) }
        return DirectoryResults().apply { addChild(directory) }
    }

    /** CodeNarc's `collectViolations`: skip suppressed rules, drop suppressed violations, order by line. */
    private fun violationsOf(source: SourceFile, ruleSet: RuleSet, uri: URI): List<Violation> {
        val suppression = source.suppressionAnalyzer
        // Closed only after every rule ran: the ASTs they report from belong to the parse results' loaders.
        return PhaseSources().use { phaseSources ->
            ruleSet.rules.map { it as Rule }.filterNot { suppression.isRuleSuppressed(it) }
                .flatMap { rule ->
                    val phase = rule.compilerPhase
                    val ruleSource = if (phase == SourceCode.DEFAULT_COMPILER_PHASE) {
                        source
                    } else {
                        phaseSources.byPhase.getOrPut(phase) { AnalysisPhaseSource(source, phase, uri, compileProfile) }
                    }
                    (ruleSource as? AnalysisPhaseSource)?.beginRule(rule.name)
                    rule.applyTo(ruleSource).filterNot { suppression.isViolationSuppressed(it) }
                }
                .sortedBy { it.lineNumber }
                // CodeNarc's results filter and sort the list they are given in place.
                .toMutableList()
                .also { skippedRules = SkippedRulesReport.of(phaseSources.byPhase.values.mapNotNull { it.skipped() }) }
        }
    }

    override fun getSourceDirectories(): List<String> = listOf(baseDirectory.toString())
}

/**
 * The sources of one file's later-phase rules, closed together. Every source is closed even when one fails to
 * close, and [use] keeps a rule's own failure in front of a failure to close (#1740).
 */
private class PhaseSources : AutoCloseable {
    val byPhase = mutableMapOf<Int, AnalysisPhaseSource>()

    override fun close() {
        val failures = byPhase.values.mapNotNull { source -> runCatching { source.close() }.exceptionOrNull() }
        val first = failures.firstOrNull() ?: return
        failures.drop(1).forEach(first::addSuppressed)
        throw first
    }
}
