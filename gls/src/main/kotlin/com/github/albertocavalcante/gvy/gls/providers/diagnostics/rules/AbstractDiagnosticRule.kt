// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.diagnostics.rules

import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.gvy.source.Utf16LineIndex
import io.github.oshai.kotlinlogging.KotlinLogging
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import java.net.URI

/**
 * Abstract base class for diagnostic rules providing common utilities.
 *
 * Subclasses only need to implement analyzeImpl() with their specific logic.
 * This base class handles syntax-error skips and provides helper methods for
 * creating diagnostics. Failures propagate to the provider's rule-cohort boundary.
 */
abstract class AbstractDiagnosticRule : DiagnosticRule {

    /** Logger for error handling. Uses subclass name for per-rule filtering. */
    protected val logger by lazy { KotlinLogging.logger(javaClass.name) }

    override suspend fun analyze(uri: URI, content: String, context: RuleContext): List<Diagnostic> {
        // Skip analysis if there are syntax errors (unless rule explicitly allows it)
        if (context.hasErrors() && !allowsErroredCode()) {
            return emptyList()
        }

        return analyzeImpl(uri, content, context)
    }

    /**
     * Implement this method with rule-specific analysis logic.
     */
    protected abstract suspend fun analyzeImpl(uri: URI, content: String, context: RuleContext): List<Diagnostic>

    /**
     * Whether this rule should run even when there are syntax errors.
     * Default is false - most rules should skip errored code.
     */
    protected open fun allowsErroredCode(): Boolean = false

    /**
     * Create a diagnostic at the specified position.
     * Automatically adds analysis type prefix to the code for clarity.
     */
    protected fun diagnostic(
        range: Range,
        message: String,
        severity: DiagnosticSeverity = defaultSeverity,
        code: String? = formatDiagnosticCode(id),
    ): Diagnostic = Diagnostic(range, message, severity, "groovy-lsp", code)

    /**
     * Convenience for a single-line range.
     */
    protected fun diagnostic(
        line: Int,
        startChar: Int,
        endChar: Int,
        message: String,
        severity: DiagnosticSeverity = defaultSeverity,
    ): Diagnostic = diagnostic(
        range = Range(Position(line, startChar), Position(line, endChar)),
        message = message,
        severity = severity,
    )

    /**
     * Format diagnostic code with analysis type prefix.
     * Examples: "H:println-debug", "A:unused-import", "S:type-mismatch"
     */
    private fun formatDiagnosticCode(ruleId: String): String {
        val prefix = when (analysisType) {
            DiagnosticAnalysisType.AST -> "A"
            DiagnosticAnalysisType.HEURISTIC -> "H"
            DiagnosticAnalysisType.SEMANTIC -> "S"
        }
        return "$prefix:$ruleId"
    }

    /**
     * Find all regex matches in content, excluding those in comments and optionally strings.
     *
     * Uses [GroovyTokenIndex] and [Utf16LineIndex] so single-line comments, multi-line block comments,
     * single/double-quoted strings, triple-quoted strings, GStrings, and slashy strings are classified
     * by the Groovy lexer rather than per-line heuristics.
     *
     * @param content The source code content to search
     * @param pattern The regex pattern to match
     * @param excludeComments Whether to skip matches inside comments (default: true)
     * @param excludeStrings Whether to skip matches inside string literals (default: false)
     * @return Sequence of LineMatch objects containing match details
     */
    protected fun findPatternMatches(
        content: String,
        pattern: Regex,
        excludeComments: Boolean = true,
        excludeStrings: Boolean = false,
    ): Sequence<LineMatch> = sequence {
        val lineIndex = Utf16LineIndex(content)
        val tokens = if (excludeComments || excludeStrings) GroovyTokenIndex.build(content) else null

        for (lineNumber in 0 until lineIndex.lineCount) {
            val lineStart = lineIndex.lineStart(lineNumber)
            val lineLength = lineIndex.lineLength(lineNumber) ?: 0
            val line = content.substring(lineStart, lineStart + lineLength)
            for (match in pattern.findAll(line)) {
                val offset = lineStart + match.range.first
                if (shouldIncludeMatch(tokens, offset, excludeComments, excludeStrings)) {
                    yield(LineMatch(lineNumber, match, line))
                }
            }
        }
    }

    private fun shouldIncludeMatch(
        tokens: GroovyTokenIndex?,
        offset: Int,
        excludeComments: Boolean,
        excludeStrings: Boolean,
    ): Boolean {
        if (tokens == null) return true
        val excludedByComment = excludeComments && tokens.isInComment(offset)
        val excludedByString = excludeStrings && tokens.isInString(offset)
        return !excludedByComment && !excludedByString
    }

    /**
     * Filtering options for [diagnosticsFromPattern].
     *
     * @property excludeComments Whether to skip matches inside comments (default: true)
     * @property excludeStrings Whether to skip matches inside string literals (default: false)
     */
    data class PatternMatchOptions(val excludeComments: Boolean = true, val excludeStrings: Boolean = false)

    /**
     * Create diagnostics from pattern matches with a custom message provider.
     *
     * @param content The source code content to search
     * @param pattern The regex pattern to match
     * @param messageProvider Function to generate diagnostic message from a match
     * @param severity The diagnostic severity level (default: rule's defaultSeverity)
     * @param options Comment and string filtering options
     * @return List of diagnostics for all matches
     */
    protected fun diagnosticsFromPattern(
        content: String,
        pattern: Regex,
        messageProvider: (LineMatch) -> String,
        severity: DiagnosticSeverity = defaultSeverity,
        options: PatternMatchOptions = PatternMatchOptions(),
    ): List<Diagnostic> = findPatternMatches(content, pattern, options.excludeComments, options.excludeStrings)
        .map { lineMatch ->
            diagnostic(
                lineMatch.lineIndex,
                lineMatch.match.range.first,
                lineMatch.match.range.last + 1,
                messageProvider(lineMatch),
                severity,
            )
        }
        .toList()

    /**
     * Data class representing a regex match on a specific line.
     *
     * @property lineIndex The zero-based line index where the match occurred
     * @property match The regex MatchResult containing match details
     * @property line The full line text where the match occurred
     */
    data class LineMatch(val lineIndex: Int, val match: MatchResult, val line: String)
}
