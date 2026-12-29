// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.groovyparser.api.GroovySourceNesting
import com.github.albertocavalcante.groovyparser.ast.CoordinateSystem
import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.gvy.diagnostics.api.CompilationAccessor
import com.github.albertocavalcante.gvy.diagnostics.api.DiagnosticProvider
import com.github.albertocavalcante.gvy.diagnostics.api.WorkspaceContext
import com.github.albertocavalcante.nativeapi.DEFAULT_MAX_NESTING
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.codenarc.results.Results
import org.codenarc.rule.Violation
import org.codenarc.rule.formatting.BlankLineBeforePackageRule
import org.codenarc.rule.formatting.ClassStartsWithBlankLineRule
import org.codenarc.rule.formatting.ConsecutiveBlankLinesRule
import org.codenarc.rule.formatting.FileEndsWithoutNewlineRule
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticCodeDescription
import org.eclipse.lsp4j.DiagnosticRelatedInformation
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.net.URI
import java.nio.file.Paths

/**
 * Service that orchestrates CodeNarc analysis and converts results to LSP diagnostics.
 * This is the main entry point for CodeNarc integration in the LSP.
 *
 * CRITICAL FIX: This implementation fixes the diagnostic triplication bug by ensuring
 * violations are only processed from leaf nodes in the CodeNarc Results hierarchy.
 */
@Suppress("TooGenericExceptionCaught") // URI filename fallback; provider failures propagate.
class CodeNarcDiagnosticProvider(
    private val workspaceContext: WorkspaceContext,
    private val compilationAccessor: CompilationAccessor? = null,
    private val rulesetResolver: RulesetResolver = HierarchicalRulesetResolver(),
    private val codeAnalyzer: CodeAnalyzer = DefaultCodeAnalyzer(),
    /** Called once per ignored workspace ruleset file, e.g. to show a message to the user. */
    private val onWorkspaceRulesetIgnored: (String) -> Unit = {},
) : DiagnosticProvider {

    private val notifiedIgnored = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    var onWorkspaceRulesetResolutionStarted: () -> Long = { 0L }
    var onWorkspaceRulesetsResolved: (Long, Map<String, String?>) -> Unit = { _, _ -> }

    companion object {
        private val logger = KotlinLogging.logger {}
        private const val LOG_FILE_NAME_LIMIT = 120
        private const val MAX_REASON_LENGTH = 200
        private const val MAX_CONFIGURATION_NAME_LENGTH = 80
        private const val CODENARC_HIGH_PRIORITY = 1
        private const val CODENARC_MEDIUM_PRIORITY = 2
        private const val CODENARC_LOW_PRIORITY = 3
    }

    override suspend fun analyze(source: String, uri: URI): List<Diagnostic> = withContext(Dispatchers.IO) {
        val config = workspaceContext.getConfiguration()
        if (!config.isEnabled) {
            return@withContext emptyList()
        }
        val fileName = extractFileName(uri)
        analyzeAndGetDiagnostics(source, fileName, uri)
    }

    /**
     * Extracts the file name from a URI for reporting purposes.
     */
    private fun extractFileName(uri: URI): String = try {
        val path = Paths.get(uri)
        path.fileName?.toString() ?: uri.toString()
    } catch (e: Exception) {
        logger.debug(e) { "Failed to extract file name from URI: $uri" }
        uri.toString()
    }

    /**
     * Analyzes the given source code and returns LSP diagnostics.
     *
     * @param sourceCode The Groovy source code to analyze
     * @param fileName The name of the file being analyzed
     * @param uri The URI of the file (optional, used for AST-aware positioning)
     * @return List of LSP diagnostics representing violations found
     */
    fun analyzeAndGetDiagnostics(sourceCode: String, fileName: String, uri: URI? = null): List<Diagnostic> {
        val prepared = prepareRuleset(uri)
        return prepared.notices + analyzeResolved(sourceCode, fileName, uri, prepared.configuration)
    }

    /** Emit configuration notices before running the analyzer so an analyzer failure cannot hide them. */
    suspend fun analyzeStreaming(source: String, uri: URI, emit: suspend (Diagnostic) -> Unit) {
        if (!workspaceContext.getConfiguration().isEnabled) return
        val prepared = withContext(Dispatchers.IO) { prepareRuleset(uri) }
        prepared.notices.forEach { emit(it) }
        val diagnostics = withContext(Dispatchers.IO) {
            analyzeResolved(source, extractFileName(uri), uri, prepared.configuration)
        }
        diagnostics.forEach { emit(it) }
    }

    private data class PreparedRuleset(val configuration: RulesetConfiguration, val notices: List<Diagnostic>)

    private fun prepareRuleset(uri: URI?): PreparedRuleset {
        val resolutionId = onWorkspaceRulesetResolutionStarted()
        val resolution = if (rulesetResolver is DetailedRulesetResolver) {
            rulesetResolver.resolveDetailed(workspaceContext, uri)
        } else {
            RulesetResolution(rulesetResolver.resolve(workspaceContext, uri), emptyMap())
        }
        val rulesetConfig = resolution.configuration
        logger.debug { "Using ruleset from: ${rulesetConfig.source}" }
        val ignored = rulesetConfig.ignoredWorkspaceRulesets
        val rejected = ignored.associateWith { resolution.rejectionReasons[it] }
        onWorkspaceRulesetsResolved(resolutionId, rejected)
        ignored.filter { notifiedIgnored.add(it) }.forEach(onWorkspaceRulesetIgnored)
        val withoutReferences = ignored.filterNot { name ->
            resolution.invalidReferences.any { it.uri == workspaceContext.root?.resolve(name)?.toUri() }
        }
        return PreparedRuleset(
            rulesetConfig,
            ignoredRulesetNotice(withoutReferences, resolution.rejectionReasons, uri) +
                invalidRulesetNotices(resolution.invalidReferences, uri),
        )
    }

    private fun runAnalyzer(
        sourceCode: String,
        fileName: String,
        configuration: RulesetConfiguration,
    ): AnalysisOutcome = if (codeAnalyzer is ReportingCodeAnalyzer) {
        codeAnalyzer.analyzeWithReport(
            sourceCode,
            fileName,
            configuration.rulesetContent,
            configuration.propertiesFile,
            configuration.compileProfile,
        )
    } else {
        AnalysisOutcome(
            codeAnalyzer.analyze(sourceCode, fileName, configuration.rulesetContent, configuration.propertiesFile),
            null,
        )
    }

    private fun analyzeResolved(
        sourceCode: String,
        fileName: String,
        uri: URI?,
        configuration: RulesetConfiguration,
    ): List<Diagnostic> {
        // Defence in depth for #3152: the rules compile the source themselves, which no cancellation can interrupt, so
        // a source the parser refused for its nesting is not handed to them. The server also skips this provider.
        if (GroovySourceNesting.scan(sourceCode, DEFAULT_MAX_NESTING).exceededAt != null) {
            logger.warn { "CodeNarc skipped $fileName: nested deeper than $DEFAULT_MAX_NESTING levels" }
            return emptyList()
        }
        logger.debug { "Starting CodeNarc analysis for: $fileName" }
        val outcome = try {
            runAnalyzer(sourceCode, fileName, configuration)
        } catch (overflow: StackOverflowError) {
            // The rules compile the source themselves, and may overflow where the server's compile did not. That is
            // this provider's failure, not the whole run's, and never a clean result (#3152).
            throw CodeAnalysisException("CodeNarc ran out of stack on $fileName; its rules did not run", overflow)
        }
        val sourceLines = sourceCode.lines()
        val violations = convertResultsToDiagnosticsFixed(outcome.results, sourceCode, sourceLines, uri)
        return (
            violations + listOfNotNull(
                outcome.skippedRules?.let {
                    skippedRulesDiagnostic(it, sourceLines)
                },
            )
            ).also { diagnostics ->
            logger.debug {
                "CodeNarc analysis completed for ${fileName.take(LOG_FILE_NAME_LIMIT)}: ${diagnostics.size} diagnostics"
            }
        }
    }

    private fun invalidRulesetNotices(references: List<InvalidRulesetReference>, uri: URI?): List<Diagnostic> =
        references.map { reference ->
            val location = reference.location
            val literal = if (location == null) {
                Range(Position(0, 0), Position(0, 0))
            } else {
                Range(
                    Position(location.line - 1, location.column - 1),
                    Position(
                        location.endLine - 1,
                        location.endColumn - 1,
                    ),
                )
            }
            val onConfiguration = uri == reference.uri
            val configurationName = extractFileName(reference.uri).take(MAX_CONFIGURATION_NAME_LENGTH)
            val reason =
                reference.reason.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(MAX_REASON_LENGTH)
                    ?: "unsupported workspace ruleset"
            Diagnostic(
                if (onConfiguration) literal else Range(Position(0, 0), Position(0, 0)),
                if (location != null) {
                    "CodeNarc configuration $configurationName is invalid: $reason. Check the ruleset reference."
                } else {
                    "CodeNarc configuration $configurationName is invalid: $reason. Check the workspace configuration."
                },
                DiagnosticSeverity.Information,
                "gvy",
                "gvy.providerFailure",
            ).apply {
                data = mapOf(
                    "provider" to "codenarc",
                    "configurationUri" to reference.uri.toString(),
                    "configurationHash" to reference.contentHash,
                )
                if (!onConfiguration) {
                    relatedInformation = listOf(
                        DiagnosticRelatedInformation(Location(reference.uri.toString(), literal), reason),
                    )
                }
            }
        }

    /**
     * Tells the user why a workspace ruleset has no effect (it is never evaluated, for security). The notice is
     * attached only to the ignored ruleset file itself, so it does not flood the Problems panel of every file.
     */
    private fun ignoredRulesetNotice(ignored: List<String>, reasons: Map<String, String>, uri: URI?): List<Diagnostic> {
        val root = workspaceContext.root
        val analysed = uri?.let { runCatching { Paths.get(it).normalize() }.getOrNull() }
        val ignoredFile = if (root != null && analysed != null) {
            ignored.find { root.resolve(it).normalize() == analysed }
        } else {
            null
        }
        return if (ignoredFile == null) {
            emptyList()
        } else {
            listOf(
                Diagnostic(
                    Range(Position(0, 0), Position(0, 0)),
                    "This CodeNarc ruleset is ignored: ${reasons[ignoredFile] ?: "unsupported workspace ruleset"}.",
                    DiagnosticSeverity.Information,
                    "CodeNarc",
                ),
            )
        }
    }

    /**
     * CRITICAL BUG FIX: Converts CodeNarc Results to LSP Diagnostics without triplication.
     *
     * The original bug was that violations were being processed multiple times because
     * CodeNarc Results form a hierarchy (DirectoryResults > FileResults > violations).
     * The fix is to ONLY process violations from leaf nodes (nodes with no children).
     */
    private fun convertResultsToDiagnosticsFixed(
        results: Results,
        sourceCode: String,
        sourceLines: List<String>,
        uri: URI?,
    ): List<Diagnostic> {
        val diagnostics = mutableListOf<Diagnostic>()

        // Get ModuleNode from compilation accessor if available (for AST-aware positioning)
        val moduleNode = uri?.let { compilationAccessor?.getAst(it) }
        val rangeCalculator = HybridRangeCalculator(moduleNode, sourceCode)

        // Collect violations only from leaf nodes to prevent triplication
        collectViolationsFromLeafNodes(results, diagnostics, sourceLines, rangeCalculator)

        logger.debug { "Total unique diagnostics generated: ${diagnostics.size}" }
        return diagnostics
    }

    /**
     * THE FIX: Recursively traverse the Results hierarchy and collect violations
     * ONLY from leaf nodes (nodes with no children).
     *
     * This prevents the triplication bug where violations were being collected
     * from both parent and child nodes in the hierarchy.
     */
    private fun collectViolationsFromLeafNodes(
        results: Results,
        diagnostics: MutableList<Diagnostic>,
        sourceLines: List<String>,
        rangeCalculator: HybridRangeCalculator,
    ) {
        logger.debug {
            "Processing ${results.javaClass.simpleName}: " +
                "${results.violations.size} violations, " +
                "${results.children.size} children"
        }

        if (results.children.isEmpty()) {
            processLeafViolations(results.violations, diagnostics, sourceLines, rangeCalculator)
            return
        }

        logger.debug { "Recursing into ${results.children.size} child results" }
        results.children
            .filterIsInstance<Results>()
            .forEach { childResult ->
                collectViolationsFromLeafNodes(childResult, diagnostics, sourceLines, rangeCalculator)
            }
    }

    private fun processLeafViolations(
        violations: Collection<Violation>,
        diagnostics: MutableList<Diagnostic>,
        sourceLines: List<String>,
        rangeCalculator: HybridRangeCalculator,
    ) {
        logger.debug { "Processing leaf node with ${violations.size} violations" }
        violations.forEach { violation ->
            val diagnostic = convertViolationToDiagnostic(violation, sourceLines, rangeCalculator)
            diagnostics.add(diagnostic)
            logger.debug { "Added diagnostic for violation: ${violation.rule.name}" }
        }
    }

    /**
     * Converts a single CodeNarc Violation to an LSP Diagnostic using our centralized coordinate system.
     * Uses HybridRangeCalculator for AST-aware positioning when available.
     */
    private fun convertViolationToDiagnostic(
        violation: Violation,
        sourceLines: List<String>,
        rangeCalculator: HybridRangeCalculator,
    ): Diagnostic {
        // A missing line denotes a file-level violation. An invalid supplied line is a provider failure.
        val reportedLine = violation.lineNumber
        // Kotlin retains a trailing empty row after CR/LF; CodeNarc's readLines omits that row.
        val finalCodeNarcLine = sourceLines.lastIndex - if (sourceLines.last().isEmpty()) 1 else 0
        // CodeNarc 3.7 reports these rules with a zero-based index. Other rules remain one-based.
        val groovyLineNumber = when {
            reportedLine == null -> 1
            violation.rule is ConsecutiveBlankLinesRule || violation.rule is BlankLineBeforePackageRule ->
                reportedLine + 1
            reportedLine == finalCodeNarcLine && violation.rule is FileEndsWithoutNewlineRule -> reportedLine + 1
            else -> reportedLine
        }
        check(groovyLineNumber in 1..sourceLines.size) {
            "Invalid CodeNarc violation line $groovyLineNumber for ${sourceLines.size} source lines"
        }
        val lspPosition = CoordinateSystem.groovyToLsp(groovyLineNumber, 1)
        val line = sourceLines[lspPosition.line]
        val (startCol, endCol) = rangeCalculator.calculateRange(violation, line)

        return Diagnostic().apply {
            range = classHeaderBraceRange(violation, sourceLines, lspPosition.line)
                ?: Range(Position(lspPosition.line, maxOf(0, startCol)), Position(lspPosition.line, endCol))
            severity = mapPriorityToSeverity(violation.rule.priority)
            source = "CodeNarc"
            message = violation.message ?: "CodeNarc violation: ${violation.rule.name}"
            code = Either.forLeft(violation.rule.name)
            CodeNarcRuleDocs.hrefFor(violation.rule)?.let { codeDescription = DiagnosticCodeDescription(it) }
        }
    }

    /** Anchors a missing blank line after a class's `{` on that header line; null keeps the original range. */
    private fun classHeaderBraceRange(violation: Violation, sourceLines: List<String>, memberLine: Int): Range? {
        val rule = violation.rule as? ClassStartsWithBlankLineRule ?: return null
        // The rule also reports single-line nested classes at the same spot; only the missing-separator message moves.
        if (violation.message != "Class does not start with a blank line after the opening brace") return null
        if (!rule.blankLineRequired || memberLine < 1 || sourceLines[memberLine].isBlank()) return null
        val header = sourceLines[memberLine - 1]
        val index = GroovyTokenIndex.build(header)
        val brace = header.indices.lastOrNull { index.isCodeAt(it) && !header[it].isWhitespace() } ?: return null
        // A header with several code braces (e.g. `class A { void m() {`) is ambiguous: keep the original range.
        if (header[brace] != '{' || header.indices.count { index.isCodeAt(it) && header[it] == '{' } != 1) return null
        return Range(Position(memberLine - 1, brace), Position(memberLine - 1, brace + 1))
    }

    /** The single hint that says rules skipped the file because it does not compile for analysis (#2749). */
    private fun skippedRulesDiagnostic(report: SkippedRulesReport, sourceLines: List<String>): Diagnostic {
        val lastLine = sourceLines.lastIndex
        val line = report.line?.coerceIn(0, lastLine) ?: 0
        val lineLength = sourceLines[line].length
        val start = if (report.line == null) 0 else (report.character ?: 0).coerceIn(0, lineLength)
        return Diagnostic(
            Range(Position(line, start), Position(line, start)),
            report.message(),
            DiagnosticSeverity.Hint,
            "CodeNarc",
            SkippedRulesReport.CODE,
        ).apply { data = mapOf("skippedRules" to report.ruleNames, "reason" to report.reason) }
    }

    /**
     * Maps CodeNarc rule priority to LSP diagnostic severity.
     */
    private fun mapPriorityToSeverity(priority: Int): DiagnosticSeverity = when (priority) {
        CODENARC_HIGH_PRIORITY -> DiagnosticSeverity.Error // High priority
        CODENARC_MEDIUM_PRIORITY -> DiagnosticSeverity.Warning // Medium priority
        CODENARC_LOW_PRIORITY -> DiagnosticSeverity.Information // Low priority
        else -> DiagnosticSeverity.Hint // Very low or unknown priority
    }
}
