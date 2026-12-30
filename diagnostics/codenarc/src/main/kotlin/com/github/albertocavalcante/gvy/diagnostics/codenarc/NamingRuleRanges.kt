// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

private val IDENTIFIER_PATTERN = Regex("""\b[a-zA-Z_]\w*""")
private val WHOLE_IDENTIFIER_PATTERN = Regex("""\b[a-zA-Z_]\w*\b""")

/** Calculate range for naming convention violations by extracting the name from [message] or falling back to syntax. */
internal fun calculateNameViolationRange(sourceLine: String, message: String, type: String): Pair<Int, Int> {
    val name = extractBracketedValue(message, "$type name")
        ?: extractBracketedValue(message, type)

    if (name != null) {
        return findIdentifierInLine(sourceLine, name)
    }

    return when (type) {
        "class" -> findIdentifierAfterKeyword(sourceLine, "class")
        "method" -> findIdentifierAfterKeyword(sourceLine, "def")
        "variable" -> {
            // Variables can be declared with "def" or with a type (e.g., "String badName").
            findIdentifierAfterKeyword(sourceLine, "def").takeIf {
                it != calculateDefaultRange(sourceLine)
            } ?: findLastIdentifier(sourceLine)
        }
        "field", "property", "parameter" -> findLastIdentifier(sourceLine)
        else -> calculateDefaultRange(sourceLine)
    }
}

/**
 * Find the last identifier after a keyword using word-boundary matching without intermediate substrings.
 * For declarations like `def String myVar`, this selects `myVar` rather than `String`.
 */
internal fun findIdentifierAfterKeyword(sourceLine: String, keyword: String): Pair<Int, Int> {
    val keywordIndex = findWordBoundaryMatch(sourceLine, keyword)
    if (keywordIndex >= 0) {
        var searchStart = keywordIndex + keyword.length
        while (searchStart < sourceLine.length && sourceLine[searchStart].isWhitespace()) {
            searchStart++
        }
        val lastMatch = IDENTIFIER_PATTERN.findAll(sourceLine, startIndex = searchStart).lastOrNull()
        if (lastMatch != null) {
            return Pair(lastMatch.range.first, lastMatch.range.last + 1)
        }
    }
    return calculateDefaultRange(sourceLine)
}

/**
 * Find the last identifier in the line (for field/property names), skipping identifiers immediately
 * followed by `(` so constructor/method calls like `new String()` are not selected over the field name.
 */
internal fun findLastIdentifier(sourceLine: String): Pair<Int, Int> {
    val identifierMatches = WHOLE_IDENTIFIER_PATTERN.findAll(sourceLine).toList()
    for (i in identifierMatches.indices.reversed()) {
        val match = identifierMatches[i]
        var nextIndex = match.range.last + 1
        while (nextIndex < sourceLine.length && sourceLine[nextIndex].isWhitespace()) {
            nextIndex++
        }
        if (nextIndex < sourceLine.length && sourceLine[nextIndex] == '(') {
            continue
        }
        return Pair(match.range.first, match.range.last + 1)
    }
    return calculateDefaultRange(sourceLine)
}

/** Calculate range for package name violations without allocating intermediate substrings. */
internal fun calculatePackageNameRange(sourceLine: String, message: String): Pair<Int, Int> {
    val packageName = extractBracketedValue(message, "package name")
    if (packageName != null) {
        val index = sourceLine.indexOf(packageName)
        if (index >= 0) return Pair(index, index + packageName.length)
    }

    val packageIndex = sourceLine.indexOf("package")
    if (packageIndex >= 0) {
        var start = packageIndex + "package".length
        while (start < sourceLine.length && sourceLine[start].isWhitespace()) {
            start++
        }
        if (start < sourceLine.length) return Pair(start, sourceLine.length)
    }
    return calculateDefaultRange(sourceLine)
}
