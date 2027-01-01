// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codeaction

import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.groovyparser.tokens.TokenContext
import com.github.albertocavalcante.groovyparser.tokens.isControlFlowEmptyBodySemicolon
import com.github.albertocavalcante.groovyparser.tokens.isGStringInterpolationBrace
import com.github.albertocavalcante.groovyparser.tokens.overlapsString
import com.github.albertocavalcante.gvy.source.Utf16LineIndex
import com.github.albertocavalcante.gvy.source.Utf16Offset
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit

private const val PACKAGE_KEYWORD = "package"

/**
 * Fix handler for TrailingWhitespace rule.
 * Removes trailing whitespace from the affected line.
 */
@Suppress("ReturnCount") // Multiple validation checks require early returns
internal fun fixTrailingWhitespace(context: FixContext): TextEdit? {
    val lineNumber = context.diagnostic.range.start.line
    val line = context.lines.getOrNull(lineNumber) ?: return null
    val trimmedLine = line.trimEnd()
    if (line == trimmedLine) return null

    val lineIndex = Utf16LineIndex(context.content)
    if (lineIndex.lineLength(lineNumber) != line.length) return null
    val lineStart = lineIndex.lineStart(lineNumber)
    val tokens = GroovyTokenIndex.build(context.content)
    if (!tokens.hasCompleteLexicalCoverage ||
        tokens.overlapsString(lineStart + trimmedLine.length, lineStart + line.length)
    ) {
        return null
    }

    val range = Range(
        Position(lineNumber, trimmedLine.length),
        Position(lineNumber, line.length),
    )
    return TextEdit(range, "")
}

/**
 * Fix handler for UnnecessarySemicolon rule.
 * Removes the trailing unnecessary code semicolon from the affected line while preserving comments and whitespace.
 */
internal fun fixUnnecessarySemicolon(context: FixContext): TextEdit? {
    val lineNumber = context.diagnostic.range.start.line
    val lineIndex = Utf16LineIndex(context.content)
    val lineLength = lineIndex.lineLength(lineNumber) ?: return null
    val lineStart = lineIndex.lineStart(lineNumber)
    val tokens = GroovyTokenIndex.build(context.content)
    val semicolonIndex = findTrailingCodeSemicolon(context.content, lineStart, lineLength, tokens)
        ?.takeUnless { tokens.isControlFlowEmptyBodySemicolon(lineStart + it) }

    return semicolonIndex?.let {
        TextEdit(Range(Position(lineNumber, it), Position(lineNumber, it + 1)), "")
    }
}

/**
 * Fix handler for ConsecutiveBlankLines rule.
 * Reduces multiple consecutive blank lines to a single blank line.
 */
@Suppress("ReturnCount") // Multiple validation checks require early returns
internal fun fixConsecutiveBlankLines(context: FixContext): TextEdit? {
    val lines = context.lines
    val diagnosticLine = context.diagnostic.range.start.line
    if (diagnosticLine < 0 || diagnosticLine >= lines.size) {
        return null
    }

    // CodeNarc reports a raw 0-based index that the diagnostic provider may treat as 1-based, so the
    // diagnostic can sit on the blank run or on the line just above it. Accept both conventions.
    val run = blankRunAt(lines, diagnosticLine) ?: blankRunAt(lines, diagnosticLine + 1) ?: return null
    if (run.last - run.first + 1 <= 1) {
        return null
    }

    val lineIndex = Utf16LineIndex(context.content)
    val editStart = lineIndex.offsetOf(run.first + 1, 0)
    val editEnd = lineIndex.offsetOf(run.last + 1, 0)
    val tokens = GroovyTokenIndex.build(context.content)
    if (!tokens.hasCompleteLexicalCoverage || tokens.overlapsString(editStart, editEnd)) {
        return null
    }

    return TextEdit(Range(Position(run.first + 1, 0), Position(run.last + 1, 0)), "")
}

/**
 * Fix handler for BlankLineBeforePackage rule.
 * Removes the run of blank lines before the package statement that the diagnostic points at.
 */
@Suppress("ReturnCount") // Multiple validation checks require early returns
internal fun fixBlankLineBeforePackage(context: FixContext): TextEdit? {
    val lines = context.lines
    val diagnosticLine = context.diagnostic.range.start.line
    if (diagnosticLine < 0 || diagnosticLine >= lines.size) {
        return null
    }

    val packageLine = findPackageLine(context.content) ?: return null
    if (packageLine == 0) {
        return null
    }

    val run = if (diagnosticLine >= packageLine) {
        blankRunAt(lines, packageLine - 1)
    } else {
        blankRunAt(lines, diagnosticLine) ?: blankRunAt(lines, diagnosticLine + 1)
    } ?: return null

    if (run.last >= packageLine) {
        return null
    }

    return TextEdit(Range(Position(run.first, 0), Position(run.last + 1, 0)), "")
}

/**
 * Fix handler for SpaceBeforeOpeningBrace rule.
 * Adds a space before an opening brace when it's missing.
 */
@Suppress("ReturnCount") // Multiple early returns for clarity in validation chain
internal fun fixSpaceBeforeOpeningBrace(context: FixContext): TextEdit? {
    val range = context.diagnostic.range
    val lineNumber = range.start.line
    val line = context.lines.getOrNull(lineNumber) ?: return null

    val braceIndex = range.start.character
    if (braceIndex <= 0 || braceIndex >= line.length) return null
    if (line[braceIndex] != '{' || line[braceIndex - 1].isWhitespace()) return null

    val lineIndex = Utf16LineIndex(context.content)
    if (lineIndex.lineLength(lineNumber) != line.length) return null
    val braceOffset = lineIndex.lineStart(lineNumber) + braceIndex
    val tokens = GroovyTokenIndex.build(context.content)
    if (!tokens.hasCompleteLexicalCoverage ||
        !tokens.isCodeAt(braceOffset) ||
        tokens.isGStringInterpolationBrace(braceOffset)
    ) {
        return null
    }

    return TextEdit(
        Range(Position(lineNumber, braceIndex), Position(lineNumber, braceIndex)),
        " ",
    )
}

/**
 * Returns the column of the trailing code `;` on the line starting at [lineStart], ignoring trailing whitespace
 * and comments, or null when the last code token on the line is not a `;` or lexical coverage is incomplete.
 */
private fun findTrailingCodeSemicolon(
    content: String,
    lineStart: Int,
    lineLength: Int,
    tokens: GroovyTokenIndex,
): Int? {
    if (!tokens.hasCompleteLexicalCoverage) return null
    val lastCodeCol = (lineLength - 1 downTo 0).firstOrNull { col ->
        val offset = lineStart + col
        !content[offset].isWhitespace() && !tokens.isInComment(offset)
    } ?: return null
    val offset = lineStart + lastCodeCol
    return lastCodeCol.takeIf { content[offset] == ';' && tokens.isCodeAt(offset) }
}

/** Returns the maximal run of blank lines containing [line], or null when [line] is out of range or not blank. */
private fun blankRunAt(lines: List<String>, line: Int): IntRange? {
    if (line < 0 || line >= lines.size || !lines[line].isBlank()) return null
    var first = line
    while (first > 0 && lines[first - 1].isBlank()) first--
    var last = line
    while (last + 1 < lines.size && lines[last + 1].isBlank()) last++
    return first..last
}

/**
 * Returns the 0-based line of the `package` declaration, skipping blank lines, shebang, line comments, and block
 * comments via [GroovyTokenIndex], or null when the first code token is not the `package` keyword.
 */
private fun findPackageLine(content: String): Int? {
    val tokens = GroovyTokenIndex.build(content)
    val firstCodeOffset = content.indices.firstOrNull { offset ->
        !content[offset].isWhitespace() && !tokens.isInComment(offset)
    } ?: return null
    val token = tokens.tokenAt(Utf16Offset(firstCodeOffset)) ?: return null
    val isPackageToken = token.context == TokenContext.Code &&
        token.end - token.start == PACKAGE_KEYWORD.length &&
        content.regionMatches(token.start, PACKAGE_KEYWORD, 0, PACKAGE_KEYWORD.length)
    return if (isPackageToken) Utf16LineIndex(content).lineAt(token.start) else null
}
