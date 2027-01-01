// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

/** Dispatch formatting rules that need specialized range logic. */
internal fun calculateFormattingRuleRange(
    ruleName: String,
    sourceLine: String,
    message: String,
    tokens: LineTokenView,
): Pair<Int, Int>? = when (ruleName) {
    "TrailingWhitespace" -> calculateTrailingWhitespaceRange(sourceLine)
    "Indentation" -> calculateIndentationRange(sourceLine)
    "SpaceAfterComma" -> calculateCommaRange(sourceLine, tokens)
    "SpaceBeforeOpeningBrace" -> calculateSpaceBeforeOpeningBraceRange(sourceLine, tokens)
    "SpaceInsideParentheses" -> calculateOpeningParenthesisRange(sourceLine, tokens)
    "SpaceAroundClosureArrow",
    "ClosureStatementOnOpeningLineOfMultipleLineClosure",
    -> calculateClosureArrowRange(sourceLine, tokens)
    "BracesForLoop" -> calculateLoopKeywordRange(sourceLine, tokens)
    "BracesForTryCatchFinally" -> calculateTryCatchFinallyKeywordRange(sourceLine, message, tokens)
    else -> null
}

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

/** Find the first code comma not followed by a space, tab, or end of line. */
internal fun calculateCommaRange(
    sourceLine: String,
    tokens: LineTokenView = LineTokenView.forLine(sourceLine),
): Pair<Int, Int> {
    for (index in sourceLine.indices) {
        if (sourceLine[index] == ',' && tokens.isCodeAt(index)) {
            val nextChar = sourceLine.getOrNull(index + 1)
            if (nextChar != null && nextChar != ' ' && nextChar != '\t') {
                return Pair(index, index + 1)
            }
        }
    }
    return findCharRangeOrDefault(sourceLine, ',', tokens)
}

/** Find the first non-interpolation code `{` not preceded by whitespace. */
internal fun calculateSpaceBeforeOpeningBraceRange(
    sourceLine: String,
    tokens: LineTokenView = LineTokenView.forLine(sourceLine),
): Pair<Int, Int> {
    val braceIndex = sourceLine.indices.firstOrNull { index ->
        sourceLine[index] == '{' &&
            index > 0 &&
            !sourceLine[index - 1].isWhitespace() &&
            tokens.isCodeAt(index) &&
            !tokens.isGStringInterpolationBrace(sourceLine, index)
    } ?: -1
    return if (braceIndex >= 0) {
        Pair(braceIndex, braceIndex + 1)
    } else {
        calculateDefaultRange(sourceLine)
    }
}

/** Find opening parenthesis violations in code, including a single trailing space when present. */
internal fun calculateOpeningParenthesisRange(
    sourceLine: String,
    tokens: LineTokenView = LineTokenView.forLine(sourceLine),
): Pair<Int, Int> {
    val parenIndex = sourceLine.indices.firstOrNull { sourceLine[it] == '(' && tokens.isCodeAt(it) } ?: -1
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

/** Find closure arrow (`->`) violations in code. */
internal fun calculateClosureArrowRange(
    sourceLine: String,
    tokens: LineTokenView = LineTokenView.forLine(sourceLine),
): Pair<Int, Int> {
    var arrowIndex = sourceLine.indexOf("->")
    while (arrowIndex >= 0) {
        if (tokens.isCodeAt(arrowIndex) && tokens.isCodeAt(arrowIndex + 1)) {
            return Pair(arrowIndex, arrowIndex + 2)
        }
        arrowIndex = sourceLine.indexOf("->", startIndex = arrowIndex + 2)
    }
    return calculateDefaultRange(sourceLine)
}

/** Return `(0, 0)` for blank lines, falling back to the default range otherwise. */
internal fun calculateEmptyLineRange(sourceLine: String): Pair<Int, Int> = if (sourceLine.isBlank()) {
    Pair(0, 0)
} else {
    calculateDefaultRange(sourceLine)
}

/** Find loop keyword (`for`, `while`, `do`) violations in code. */
internal fun calculateLoopKeywordRange(
    sourceLine: String,
    tokens: LineTokenView = LineTokenView.forLine(sourceLine),
): Pair<Int, Int> = findKeywordInLine(sourceLine, "for", tokens)
    ?: findKeywordInLine(sourceLine, "while", tokens)
    ?: findKeywordInLine(sourceLine, "do", tokens)
    ?: calculateDefaultRange(sourceLine)

/** Find `try`/`catch`/`finally` keyword violations in code, preferring the keyword named in [message]. */
internal fun calculateTryCatchFinallyKeywordRange(
    sourceLine: String,
    message: String,
    tokens: LineTokenView = LineTokenView.forLine(sourceLine),
): Pair<Int, Int> {
    val keyword = when {
        message.contains("catch", ignoreCase = true) -> "catch"
        message.contains("finally", ignoreCase = true) -> "finally"
        message.contains("try", ignoreCase = true) -> "try"
        else -> null
    }

    return keyword?.let { findKeywordInLine(sourceLine, it, tokens) }
        ?: findKeywordInLine(sourceLine, "try", tokens)
        ?: findKeywordInLine(sourceLine, "catch", tokens)
        ?: findKeywordInLine(sourceLine, "finally", tokens)
        ?: calculateDefaultRange(sourceLine)
}
