// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

/** Highlight the entire line after leading whitespace. */
internal fun calculateFullLineRange(sourceLine: String): Pair<Int, Int> {
    val startIndex = sourceLine.indexOfFirst { !it.isWhitespace() }
    return if (startIndex >= 0) {
        Pair(startIndex, sourceLine.length)
    } else {
        Pair(0, sourceLine.length)
    }
}

/** Find trailing whitespace and highlight from its start to end of line. */
internal fun calculateTrailingWhitespaceRange(sourceLine: String): Pair<Int, Int> {
    val trimmedLength = sourceLine.trimEnd().length
    return if (trimmedLength < sourceLine.length) {
        Pair(trimmedLength, sourceLine.length)
    } else {
        calculateDefaultRange(sourceLine)
    }
}

/** Highlight leading indentation from start of line to first non-whitespace character. */
internal fun calculateIndentationRange(sourceLine: String): Pair<Int, Int> {
    val firstNonWhitespace = sourceLine.indexOfFirst { !it.isWhitespace() }
    return when {
        firstNonWhitespace > 0 -> Pair(0, firstNonWhitespace)
        // No indentation at all – highlight at least the first character
        firstNonWhitespace == 0 -> Pair(0, 1)
        // Line is all whitespace
        else -> Pair(0, sourceLine.length)
    }
}

/** Find the first comma not followed by a space, tab, or end of line. */
internal fun calculateCommaRange(sourceLine: String): Pair<Int, Int> {
    var index = 0
    while (index < sourceLine.length) {
        if (sourceLine[index] == ',') {
            val nextChar = sourceLine.getOrNull(index + 1)
            if (nextChar != null && nextChar != ' ' && nextChar != '\t') {
                return Pair(index, index + 1)
            }
        }
        index++
    }
    return findCharRangeOrDefault(sourceLine, ',')
}

/** Find opening parenthesis violations, including a single trailing space when present. */
internal fun calculateOpeningParenthesisRange(sourceLine: String): Pair<Int, Int> {
    val parenIndex = sourceLine.indexOf('(')
    return if (parenIndex >= 0) {
        if (parenIndex + 1 < sourceLine.length && sourceLine[parenIndex + 1] == ' ') {
            Pair(parenIndex, parenIndex + 2)
        } else {
            Pair(parenIndex, parenIndex + 1)
        }
    } else {
        calculateDefaultRange(sourceLine)
    }
}

/** Find closure arrow (`->`) violations. */
internal fun calculateClosureArrowRange(sourceLine: String): Pair<Int, Int> {
    val arrowIndex = sourceLine.indexOf("->")
    return if (arrowIndex >= 0) {
        Pair(arrowIndex, arrowIndex + 2)
    } else {
        calculateDefaultRange(sourceLine)
    }
}

/** Return `(0, 0)` for blank lines, falling back to the default range otherwise. */
internal fun calculateEmptyLineRange(sourceLine: String): Pair<Int, Int> = if (sourceLine.isBlank()) {
    Pair(0, 0)
} else {
    calculateDefaultRange(sourceLine)
}

/** Find loop keyword (`for`, `while`, `do`) violations. */
internal fun calculateLoopKeywordRange(sourceLine: String): Pair<Int, Int> = findKeywordInLine(sourceLine, "for")
    ?: findKeywordInLine(sourceLine, "while")
    ?: findKeywordInLine(sourceLine, "do")
    ?: calculateDefaultRange(sourceLine)

/** Find `try`/`catch`/`finally` keyword violations, preferring the keyword named in [message]. */
internal fun calculateTryCatchFinallyKeywordRange(sourceLine: String, message: String): Pair<Int, Int> {
    val keyword = when {
        message.contains("catch", ignoreCase = true) -> "catch"
        message.contains("finally", ignoreCase = true) -> "finally"
        message.contains("try", ignoreCase = true) -> "try"
        else -> null
    }

    return keyword?.let { findKeywordInLine(sourceLine, it) }
        ?: findKeywordInLine(sourceLine, "try")
        ?: findKeywordInLine(sourceLine, "catch")
        ?: findKeywordInLine(sourceLine, "finally")
        ?: calculateDefaultRange(sourceLine)
}
