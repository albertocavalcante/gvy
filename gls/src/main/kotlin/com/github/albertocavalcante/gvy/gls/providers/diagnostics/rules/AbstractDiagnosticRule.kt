// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.diagnostics.rules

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
     * Handles both single-line comments (`//`) and block comments (`/* ... */`, including multi-line
     * block comments) while ignoring comment markers inside single- or double-quoted string literals.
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
        val lines = content.lines()
        var inBlockComment = false

        for ((lineIndex, line) in lines.withIndex()) {
            val commentMask = if (excludeComments) {
                val (mask, continuesBlockComment) = computeCommentMask(line, inBlockComment)
                inBlockComment = continuesBlockComment
                mask
            } else {
                null
            }

            var searchFrom = 0
            while (true) {
                val match = pattern.find(line, searchFrom) ?: break

                val shouldInclude = shouldIncludeMatch(
                    match = match,
                    line = line,
                    commentMask = commentMask,
                    excludeStrings = excludeStrings,
                )

                if (shouldInclude) {
                    yield(LineMatch(lineIndex, match, line))
                }

                val nextStart = if (match.range.isEmpty()) match.range.first + 1 else match.range.last + 1
                if (nextStart > line.length) break
                searchFrom = nextStart
            }
        }
    }

    /**
     * Marks every character index on [line] that belongs to a `//` or `/* ... */` comment.
     * Returns the per-character mask and whether a block comment remains open at end-of-line.
     */
    private fun computeCommentMask(line: String, startsInBlockComment: Boolean): Pair<BooleanArray, Boolean> {
        val mask = BooleanArray(line.length)
        var inBlockComment = startsInBlockComment
        var stringChar: Char? = null
        var i = 0

        while (i < line.length) {
            when {
                inBlockComment -> {
                    mask[i] = true
                    if (line.startsWith("*/", i)) {
                        mask[i + 1] = true
                        inBlockComment = false
                        i += 2
                    } else {
                        i++
                    }
                }
                stringChar != null -> {
                    if (line[i] == stringChar && !isEscaped(line, i)) {
                        stringChar = null
                    }
                    i++
                }
                isQuote(line[i]) -> {
                    stringChar = line[i]
                    i++
                }
                line.startsWith("//", i) -> {
                    mask.fill(true, i, line.length)
                    break
                }
                line.startsWith("/*", i) -> {
                    mask[i] = true
                    mask[i + 1] = true
                    inBlockComment = true
                    i += 2
                }
                else -> i++
            }
        }

        return mask to inBlockComment
    }

    /**
     * Determine if a regex match should be included in results.
     *
     * This helper extracts the match filtering logic to reduce complexity.
     */
    private fun shouldIncludeMatch(
        match: MatchResult,
        line: String,
        commentMask: BooleanArray?,
        excludeStrings: Boolean,
    ): Boolean {
        if (commentMask != null && match.range.first < commentMask.size && commentMask[match.range.first]) {
            return false
        }

        // Check if match is in a string literal
        if (excludeStrings && isInString(line, match.range.first)) {
            return false
        }

        return true
    }

    /**
     * Create diagnostics from pattern matches with a custom message provider.
     *
     * @param content The source code content to search
     * @param pattern The regex pattern to match
     * @param messageProvider Function to generate diagnostic message from a match
     * @param severity The diagnostic severity level (default: rule's defaultSeverity)
     * @param excludeComments Whether to skip matches inside comments (default: true)
     * @param excludeStrings Whether to skip matches inside string literals (default: false)
     * @return List of diagnostics for all matches
     */
    protected fun diagnosticsFromPattern(
        content: String,
        pattern: Regex,
        messageProvider: (LineMatch) -> String,
        severity: DiagnosticSeverity = defaultSeverity,
        excludeComments: Boolean = true,
        excludeStrings: Boolean = false,
    ): List<Diagnostic> = findPatternMatches(content, pattern, excludeComments, excludeStrings)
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
     * Check if a position in a line is inside a string literal.
     * Handles both single and double quotes, and respects escape sequences.
     *
     * Note: This is a simplified implementation that only handles basic string literals
     * with single (') and double (") quotes. It does not handle Groovy's triple-quoted
     * strings (''' or """), slashy strings (/.../), or dollar-slashy strings ($/.../$).
     * For more accurate string detection, consider using AST-based analysis.
     *
     * @param line The line to check
     * @param position The character position to check
     * @return true if the position is inside a string literal
     */
    protected fun isInString(line: String, position: Int): Boolean {
        var inString = false
        var stringChar: Char? = null

        for (i in 0 until position.coerceAtMost(line.length)) {
            val char = line[i]
            if (isQuote(char)) {
                if (!inString) {
                    inString = true
                    stringChar = char
                } else if (char == stringChar && !isEscaped(line, i)) {
                    inString = false
                    stringChar = null
                }
            }
        }

        return inString
    }

    /**
     * Check if a character at a given index is escaped with a backslash.
     * Handles multiple consecutive backslashes correctly.
     *
     * @param line The line containing the character
     * @param index The index of the character to check
     * @return true if the character is escaped (odd number of preceding backslashes)
     */
    protected fun isEscaped(line: String, index: Int): Boolean {
        var backslashCount = 0
        var currentIndex = index - 1
        while (currentIndex >= 0 && line[currentIndex] == '\\') {
            backslashCount++
            currentIndex--
        }
        return backslashCount % 2 == 1
    }

    /**
     * Check if a character is a quote character (single or double quote).
     */
    private fun isQuote(char: Char): Boolean = char == '"' || char == '\''

    /**
     * Data class representing a regex match on a specific line.
     *
     * @property lineIndex The zero-based line index where the match occurred
     * @property match The regex MatchResult containing match details
     * @property line The full line text where the match occurred
     */
    data class LineMatch(val lineIndex: Int, val match: MatchResult, val line: String)
}
