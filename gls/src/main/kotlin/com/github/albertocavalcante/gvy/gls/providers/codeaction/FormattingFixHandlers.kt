// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.codeaction

import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit

/**
 * Fix handler for TrailingWhitespace rule.
 * Removes trailing whitespace from the affected line.
 */
internal fun fixTrailingWhitespace(context: FixContext): TextEdit? {
    val lineNumber = context.diagnostic.range.start.line
    if (lineNumber < 0 || lineNumber >= context.lines.size) {
        return null
    }

    val line = context.lines[lineNumber]
    val trimmedLine = line.trimEnd()
    if (line == trimmedLine) {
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
 * Removes the unnecessary semicolon from the end of a statement.
 */
internal fun fixUnnecessarySemicolon(context: FixContext): TextEdit? {
    val lineNumber = context.diagnostic.range.start.line
    if (lineNumber < 0 || lineNumber >= context.lines.size) {
        return null
    }

    val line = context.lines[lineNumber]
    val trimmedLine = line.trimEnd()
    if (trimmedLine.isEmpty() || trimmedLine.last() != ';') {
        return null
    }

    val semicolonIndex = trimmedLine.length - 1
    val range = Range(
        Position(lineNumber, semicolonIndex),
        Position(lineNumber, semicolonIndex + 1),
    )
    return TextEdit(range, "")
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

    val packageLine = findPackageLine(lines) ?: return null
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
    if (lineNumber < 0 || lineNumber >= context.lines.size) return null

    val line = context.lines[lineNumber]
    val braceIndex = range.start.character
    if (braceIndex < 0 || braceIndex >= line.length || line[braceIndex] != '{') {
        return null
    }

    if (braceIndex > 0 && line[braceIndex - 1].isWhitespace()) {
        return null
    }

    return TextEdit(
        Range(Position(lineNumber, braceIndex), Position(lineNumber, braceIndex)),
        " ",
    )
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
 * Returns the index of the `package` declaration, skipping blank lines, line comments, and block comments,
 * or null when the first code line is not a package declaration.
 */
private fun findPackageLine(lines: List<String>): Int? {
    var inBlockComment = false
    for ((index, raw) in lines.withIndex()) {
        val (text, stillInBlock) = stripComments(raw.trim(), inBlockComment)
        inBlockComment = stillInBlock
        if (text.isNotEmpty() && !text.startsWith("//") && !text.startsWith("#!")) {
            return if (text.startsWith("package ") || text.startsWith("package\t")) index else null
        }
    }
    return null
}

/** Removes leading block comments from [text]; returns the remaining code and whether a block comment is still open. */
private fun stripComments(text: String, startInBlock: Boolean): Pair<String, Boolean> {
    var rest = text
    var inBlock = startInBlock
    var done = false
    while (!done) {
        if (inBlock) {
            val close = rest.indexOf("*/")
            if (close < 0) {
                rest = ""
                done = true
            } else {
                rest = rest.substring(close + 2).trim()
                inBlock = false
            }
        } else if (rest.startsWith("/*")) {
            inBlock = true
            rest = rest.substring(2)
        } else {
            done = true
        }
    }
    return rest to inBlock
}
