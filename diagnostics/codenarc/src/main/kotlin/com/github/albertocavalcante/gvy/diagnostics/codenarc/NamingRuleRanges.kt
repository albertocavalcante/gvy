// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

private val IDENTIFIER_PATTERN = Regex("""\b[a-zA-Z_]\w*""")
private val WHOLE_IDENTIFIER_PATTERN = Regex("""\b[a-zA-Z_]\w*\b""")

/** Calculate range for naming convention violations by extracting the name from [message] or falling back to syntax. */
internal fun calculateNameViolationRange(
    sourceLine: String,
    message: String,
    type: String,
    tokens: LineTokenView = LineTokenView.forLine(sourceLine),
): Pair<Int, Int> {
    val name = extractBracketedValue(message, "$type name")
        ?: extractBracketedValue(message, type)

    if (name != null) {
        return findIdentifierInLine(sourceLine, name, tokens)
    }

    return when (type) {
        "class" -> findIdentifierAfterKeyword(sourceLine, "class", tokens)
        "method" -> findIdentifierAfterKeyword(sourceLine, "def", tokens)
        "variable" -> {
            // Variables can be declared with "def" or with a type (e.g., "String badName").
            findIdentifierAfterKeyword(sourceLine, "def", tokens).takeIf {
                it != calculateDefaultRange(sourceLine)
            } ?: findLastIdentifier(sourceLine, tokens)
        }
        "field", "property", "parameter" -> findLastIdentifier(sourceLine, tokens)
        else -> calculateDefaultRange(sourceLine)
    }
}

/**
 * Find the last code identifier after a keyword using word-boundary matching without intermediate substrings.
 * For declarations like `def String myVar`, this selects `myVar` rather than `String`.
 */
internal fun findIdentifierAfterKeyword(
    sourceLine: String,
    keyword: String,
    tokens: LineTokenView = LineTokenView.forLine(sourceLine),
): Pair<Int, Int> {
    val keywordIndex = findWordBoundaryMatch(sourceLine, keyword, tokens)
    if (keywordIndex >= 0) {
        var searchStart = keywordIndex + keyword.length
        while (searchStart < sourceLine.length && sourceLine[searchStart].isWhitespace()) {
            searchStart++
        }
        val lastMatch = IDENTIFIER_PATTERN.findAll(sourceLine, startIndex = searchStart)
            .filter { tokens.isCodeAt(it.range.first) }
            .lastOrNull()
        if (lastMatch != null) {
            return Pair(lastMatch.range.first, lastMatch.range.last + 1)
        }
    }
    return calculateDefaultRange(sourceLine)
}

/**
 * Find the last code identifier in the line (for field/property names), skipping identifiers immediately
 * followed by `(` so constructor/method calls like `new String()` are not selected over the field name.
 */
internal fun findLastIdentifier(
    sourceLine: String,
    tokens: LineTokenView = LineTokenView.forLine(sourceLine),
): Pair<Int, Int> {
    val identifierMatches = WHOLE_IDENTIFIER_PATTERN.findAll(sourceLine)
        .filter { tokens.isCodeAt(it.range.first) }
        .toList()
    for (i in identifierMatches.indices.reversed()) {
        val match = identifierMatches[i]
        var nextIndex = match.range.last + 1
        while (nextIndex < sourceLine.length && sourceLine[nextIndex].isWhitespace()) {
            nextIndex++
        }
        if (nextIndex >= sourceLine.length || sourceLine[nextIndex] != '(') {
            return Pair(match.range.first, match.range.last + 1)
        }
    }
    return calculateDefaultRange(sourceLine)
}

/** Calculate range for package name violations without allocating intermediate substrings. */
internal fun calculatePackageNameRange(
    sourceLine: String,
    message: String,
    tokens: LineTokenView = LineTokenView.forLine(sourceLine),
): Pair<Int, Int> {
    val packageName = extractBracketedValue(message, "package name")
    if (packageName != null) {
        var index = sourceLine.indexOf(packageName)
        while (index >= 0) {
            if (tokens.isCodeAt(index)) return Pair(index, index + packageName.length)
            index = sourceLine.indexOf(packageName, startIndex = index + 1)
        }
    }

    val packageIndex = findWordBoundaryMatch(sourceLine, "package", tokens)
    if (packageIndex >= 0) {
        var start = packageIndex + "package".length
        while (start < sourceLine.length && sourceLine[start].isWhitespace()) {
            start++
        }
        if (start < sourceLine.length) return Pair(start, sourceLine.length)
    }
    return calculateDefaultRange(sourceLine)
}
