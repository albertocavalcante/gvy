// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.groovyparser.tokens.TokenContext
import com.github.albertocavalcante.groovyparser.tokens.isGStringInterpolationBrace
import com.github.albertocavalcante.gvy.source.Utf16LineIndex
import com.github.albertocavalcante.gvy.source.Utf16Offset
import org.codehaus.groovy.ast.ModuleNode
import org.codenarc.rule.Violation

/**
 * Hybrid range calculator that delegates to AST or heuristic based on rule support.
 *
 * Strategy:
 * 1. For AST-supported rules (ClassName, MethodName, FieldName, UnusedVariable, UnusedImport):
 *    - If ModuleNode is available, try AST-based positioning first
 *    - If AST lookup fails, fall back to heuristic
 * 2. For all other rules: use heuristic positioning directly
 *
 * This provides improved accuracy for supported rules while maintaining full
 * coverage through the proven heuristic approach.
 *
 * @param moduleNode The native Groovy AST, or null if unavailable
 * @param source The captured original document, if available
 * @see AstAwareRangeCalculator for AST-based positioning
 * @see RuleRangeCalculator for heuristic positioning
 */
class HybridRangeCalculator @JvmOverloads constructor(
    private val moduleNode: ModuleNode?,
    private val source: String? = null,
) {
    private val dotClassCalculator by lazy { source?.let(::DotClassRangeCalculator) }
    private val fileLines: Utf16LineIndex? by lazy { source?.let(::Utf16LineIndex) }
    private val fileTokens: GroovyTokenIndex? by lazy { source?.let(GroovyTokenIndex::build) }

    // Lazy initialization - only create if needed
    private val astCalculator: AstAwareRangeCalculator? by lazy {
        moduleNode?.let { AstAwareRangeCalculator(AstNodeFinder(it)) }
    }

    /**
     * Calculate the range for a violation using the best available method.
     *
     * @param violation The CodeNarc violation
     * @param fallbackLine The original captured document line; the parameter name is retained for source compatibility.
     * @return Pair of (startColumn, endColumn) in 0-based LSP coordinates
     */
    fun calculateRange(violation: Violation, fallbackLine: String): Pair<Int, Int> {
        val ruleName = violation.rule.name

        // Dot-class matching needs the lexical state of the entire captured document.
        if (ruleName == "UnnecessaryDotClass" && source != null) {
            val line = (violation.lineNumber ?: 1) - 1
            return requireNotNull(dotClassCalculator).calculateRange(violation.message.orEmpty(), line)
        }

        val lineTokens = lineTokensFor(violation, fallbackLine)

        // For AST-supported rules, try AST path first
        if (AstAwareRangeCalculator.isSupported(ruleName) && astCalculator != null) {
            val astRange = astCalculator?.calculateRangeInSource(violation, fallbackLine, lineTokens)
            if (astRange != null) {
                return astRange
            }
            // AST lookup failed - fall through to heuristic
        }

        // Use heuristic for unsupported rules or when AST fails
        return RuleRangeCalculator.calculateRangeInSource(violation, fallbackLine, lineTokens)
    }

    private fun lineTokensFor(violation: Violation, fallbackLine: String): LineTokenView {
        val fullSource = source
        val lines = fileLines
        val tokens = fileTokens
        if (fullSource != null && lines != null && tokens != null) {
            val lineIndex = (violation.lineNumber ?: 1) - 1
            val lineStart = if (lines.lineLength(lineIndex) == fallbackLine.length) lines.lineStart(lineIndex) else -1
            if (lineStart >= 0 && fullSource.regionMatches(lineStart, fallbackLine, 0, fallbackLine.length)) {
                return LineTokenView(tokens, lineStart)
            }
        }
        return LineTokenView.forLine(fallbackLine)
    }
}

/**
 * Lexical view of a single source line backed by either a file-wide [GroovyTokenIndex]
 * or a line-level fallback index.
 */
internal class LineTokenView(private val tokens: GroovyTokenIndex, private val lineStart: Int) {
    /** True when [column] is covered by a Groovy code token (or outside comments/strings on incomplete lex). */
    fun isCodeAt(column: Int): Boolean {
        val offset = lineStart + column
        return if (tokens.hasCompleteLexicalCoverage) {
            tokens.isCodeAt(offset)
        } else {
            !tokens.isInCommentOrString(offset)
        }
    }

    /** True when [column] lies inside a line or block comment. */
    fun isInComment(column: Int): Boolean = tokens.isInComment(lineStart + column)

    /** True when [column] is the opening `{` of a GString interpolation (`${...}`). */
    fun isGStringInterpolationBrace(sourceLine: String, column: Int): Boolean {
        if (column !in sourceLine.indices || sourceLine[column] != '{') return false
        val offset = lineStart + column
        return tokens.isGStringInterpolationBrace(offset) ||
            (!tokens.hasCompleteLexicalCoverage && column > 0 && sourceLine[column - 1] == '$')
    }

    /** True when [column] opens a double-quoted string or GString token, not a quote in a comment or `'...'`. */
    fun isDoubleQuotedStringStart(sourceLine: String, column: Int): Boolean {
        if (column !in sourceLine.indices || sourceLine[column] != '"') return false
        val offset = lineStart + column
        if (tokens.isInComment(offset)) return false
        val span = tokens.tokenAt(Utf16Offset(offset)) ?: return !tokens.hasCompleteLexicalCoverage
        return span.start == offset &&
            (span.context == TokenContext.StringLiteral || span.context == TokenContext.GString)
    }

    /**
     * Finds a double-quoted string/GString on [sourceLine]. When [preferredContent] is given, only a literal whose raw
     * or unescaped value matches [preferredContent] is returned so an unrelated string on the line is never hijacked.
     */
    fun findDoubleQuotedRange(sourceLine: String, preferredContent: String?): Pair<Int, Int>? =
        if (preferredContent != null) {
            findMatchingDoubleQuotedRange(sourceLine, preferredContent)
        } else {
            findFirstDoubleQuotedRange(sourceLine)
        }

    /** Finds the closing `)` matching the code `(` at [openParenIndex], skipping strings/comments/slashy literals. */
    fun findMatchingCloseParen(sourceLine: String, openParenIndex: Int): Int {
        var depth = 0
        for (index in openParenIndex until sourceLine.length) {
            if (isCodeAt(index)) {
                val c = sourceLine[index]
                when (c) {
                    '(' -> depth++
                    ')' -> depth--
                }
                if (c == ')' && depth == 0) return index
            }
        }
        return -1
    }

    private fun findMatchingDoubleQuotedRange(sourceLine: String, preferredContent: String): Pair<Int, Int>? {
        var startQuote = sourceLine.indexOf('"')
        while (startQuote >= 0) {
            val endColumn = if (isDoubleQuotedStringStart(sourceLine, startQuote)) {
                findDoubleQuotedEnd(sourceLine, startQuote)
            } else {
                -1
            }
            if (endColumn >= 0 && literalMatchesContent(sourceLine, startQuote, endColumn, preferredContent)) {
                return Pair(startQuote, endColumn)
            }
            val nextStart = if (endColumn > startQuote) endColumn else startQuote + 1
            startQuote = sourceLine.indexOf('"', startIndex = nextStart)
        }
        return null
    }

    private fun literalMatchesContent(
        sourceLine: String,
        startQuote: Int,
        endColumn: Int,
        preferredContent: String,
    ): Boolean {
        val delimiterLength = if (sourceLine.startsWith(TRIPLE_DOUBLE_QUOTE, startQuote)) {
            TRIPLE_DOUBLE_QUOTE.length
        } else {
            1
        }
        if (endColumn - startQuote < delimiterLength * 2) return false
        val rawInterior = sourceLine.substring(startQuote + delimiterLength, endColumn - delimiterLength)
        return rawInterior == preferredContent || decodeDoubleQuoted(rawInterior) == preferredContent
    }

    private fun findFirstDoubleQuotedRange(sourceLine: String): Pair<Int, Int>? {
        var startQuote = sourceLine.indexOf('"')
        while (startQuote >= 0) {
            if (isDoubleQuotedStringStart(sourceLine, startQuote)) {
                val endColumn = findDoubleQuotedEnd(sourceLine, startQuote)
                return if (endColumn >= 0) Pair(startQuote, endColumn) else null
            }
            startQuote = sourceLine.indexOf('"', startIndex = startQuote + 1)
        }
        return null
    }

    private fun findDoubleQuotedEnd(sourceLine: String, startQuote: Int): Int {
        if (sourceLine.startsWith(TRIPLE_DOUBLE_QUOTE, startQuote)) {
            val close = sourceLine.indexOf(TRIPLE_DOUBLE_QUOTE, startIndex = startQuote + TRIPLE_DOUBLE_QUOTE.length)
            return if (close >= 0) close + TRIPLE_DOUBLE_QUOTE.length else -1
        }
        var i = startQuote + 1
        while (i < sourceLine.length) {
            when (sourceLine[i]) {
                '\\' -> i += 2
                '"' -> return i + 1
                else -> i++
            }
        }
        return -1
    }

    private fun decodeDoubleQuoted(raw: String): String {
        if ('\\' !in raw) return raw
        val result = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '\\' && i + 1 < raw.length) {
                i += appendEscape(raw, i, result)
            } else {
                result.append(raw[i])
                i++
            }
        }
        return result.toString()
    }

    private fun appendEscape(raw: String, index: Int, out: StringBuilder): Int {
        val next = raw[index + 1]
        if (next == 'u' && index + UNICODE_ESCAPE_ADVANCE <= raw.length) {
            val codePoint = raw.substring(index + 2, index + UNICODE_ESCAPE_ADVANCE).toIntOrNull(HEX_RADIX)
            if (codePoint != null) {
                out.append(codePoint.toChar())
                return UNICODE_ESCAPE_ADVANCE
            }
        }
        val decoded = when (next) {
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'b' -> '\b'
            'f' -> '\u000C'
            '\\', '"', '\'', '$' -> next
            else -> null
        }
        if (decoded != null) {
            out.append(decoded)
        } else {
            out.append('\\').append(next)
        }
        return 2
    }

    companion object {
        private const val TRIPLE_DOUBLE_QUOTE = "\"\"\""
        private const val HEX_RADIX = 16
        private const val UNICODE_ESCAPE_ADVANCE = 6

        fun forLine(sourceLine: String): LineTokenView = LineTokenView(GroovyTokenIndex.build(sourceLine), 0)
    }
}
