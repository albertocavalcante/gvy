// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

private val CONTAINER_PREFIX_REGEX = Regex("""^(?:[ ]{0,3}(?:>[ \t]?|[-+*][ \t]+|[0-9]{1,9}[.)][ \t]+))*[ ]{0,3}""")
private val CONTINUATION_PREFIX_REGEX = Regex("""^(?:[ ]{0,3}>[ \t]?)*[ \t]*""")

private data class ReferenceDefMatch(val label: String, val dest: String, val endExclusive: Int)

/**
 * Structurally neutralizes CommonMark reference-style link definitions pointing to unsafe schemes,
 * including definitions inside blockquotes (`>`), list items (`-`, `+`, `*`, `1.`), or with
 * multi-line labels or titles.
 */
internal fun neutralizeUnsafeReferenceDefinitions(text: String): String {
    val out = StringBuilder(text.length)
    var lineStart = 0
    while (lineStart < text.length) {
        val lineEnd = text.indexOf('\n', lineStart).let { if (it == -1) text.length else it }
        val line = text.substring(lineStart, lineEnd)
        val prefixLen = CONTAINER_PREFIX_REGEX.find(line)?.value?.length ?: 0
        val bracketIndex = lineStart + prefixLen
        val match = if (bracketIndex < lineEnd && text[bracketIndex] == '[' && !isEscaped(text, bracketIndex)) {
            parseReferenceLinkDefinition(text, bracketIndex)
        } else {
            null
        }
        if (match != null && !isAllowedLinkDestination(match.dest)) {
            out.append(text, lineStart, bracketIndex)
            out.append(match.label.replace('\n', ' ').trim())
            lineStart = match.endExclusive
            if (lineStart < text.length && text[lineStart] == '\n') {
                out.append('\n')
                lineStart++
            }
        } else {
            val nextStart = if (lineEnd < text.length) lineEnd + 1 else text.length
            out.append(text, lineStart, nextStart)
            lineStart = nextStart
        }
    }
    return out.toString()
}

private fun parseReferenceLinkDefinition(text: String, openBracket: Int): ReferenceDefMatch? {
    val (label, afterColon) = parseReferenceLabel(text, openBracket) ?: return null
    val destStart = skipOptionalNewlineAndSpaces(text, afterColon)
    val (dest, afterDest) = readReferenceDestination(text, destStart) ?: return null
    return resolveReferenceDefEnd(text, afterDest)?.let { ReferenceDefMatch(label, dest, it) }
}

private fun parseReferenceLabel(text: String, openBracket: Int): Pair<String, Int>? {
    val closeBracket = findReferenceLabelEnd(text, openBracket) ?: return null
    val colonIndex = closeBracket + 1
    val label = text.substring(openBracket + 1, closeBracket)
    return if (colonIndex < text.length && text[colonIndex] == ':' && label.isNotBlank()) {
        label to (colonIndex + 1)
    } else {
        null
    }
}

private fun resolveReferenceDefEnd(text: String, afterDest: Int): Int? {
    val titleEnd = tryReadReferenceTitle(text, afterDest)
    if (titleEnd != null) return titleEnd
    val destLineEnd = skipHorizontalSpaces(text, afterDest)
    return destLineEnd.takeIf { isLineEnd(text, it) }
}

private fun findReferenceLabelEnd(text: String, openBracket: Int): Int? {
    var i = openBracket + 1
    while (i < text.length) {
        val ch = text[i]
        val unescaped = !isEscaped(text, i)
        if (unescaped && ch == ']') return i
        if (isDisallowedInLabel(text, i, ch, unescaped)) return null
        i++
    }
    return null
}

private fun isDisallowedInLabel(text: String, index: Int, ch: Char, unescaped: Boolean): Boolean =
    (unescaped && ch == '[') || (ch == '\n' && isBlankLineAhead(text, index + 1))

private fun readReferenceDestination(text: String, start: Int): Pair<String, Int>? {
    if (start >= text.length || text[start] == '\n') return null
    if (text[start] == '<') {
        val end = skipAngleBracketDest(text, start) ?: return null
        return text.substring(start, end) to end
    }
    var i = start
    while (i < text.length && !text[i].isWhitespace()) i++
    return if (i > start) text.substring(start, i) to i else null
}

private fun tryReadReferenceTitle(text: String, afterDest: Int): Int? {
    val (contentStart, closeQuote) = findTitleStart(text, afterDest) ?: return null
    var i = contentStart
    while (i < text.length) {
        val ch = text[i]
        if (ch == closeQuote && !isEscaped(text, i)) {
            val end = skipHorizontalSpaces(text, i + 1)
            return end.takeIf { isLineEnd(text, it) }
        }
        if (ch == '\n' && isBlankLineAhead(text, i + 1)) return null
        i++
    }
    return null
}

private fun findTitleStart(text: String, afterDest: Int): Pair<Int, Char>? {
    val wsEnd = skipOptionalNewlineAndSpaces(text, afterDest)
    if (wsEnd <= afterDest || wsEnd >= text.length) return null
    val closeQuote = when (text[wsEnd]) {
        '"' -> '"'
        '\'' -> '\''
        '(' -> ')'
        else -> null
    } ?: return null
    return (wsEnd + 1) to closeQuote
}

private fun isLineEnd(text: String, index: Int): Boolean = index == text.length || text[index] == '\n'

private fun skipOptionalNewlineAndSpaces(text: String, start: Int): Int {
    var i = skipHorizontalSpaces(text, start)
    if (i < text.length && text[i] == '\n') {
        val nextLineStart = i + 1
        val nextLineEnd = text.indexOf('\n', nextLineStart).let { if (it == -1) text.length else it }
        val prefixLen = CONTINUATION_PREFIX_REGEX.find(text.substring(nextLineStart, nextLineEnd))?.value?.length ?: 0
        i = nextLineStart + prefixLen
    }
    return i
}

private fun skipHorizontalSpaces(text: String, start: Int): Int {
    var i = start
    while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i++
    return i
}

private fun isBlankLineAhead(text: String, lineStart: Int): Boolean {
    val end = skipHorizontalSpaces(text, lineStart)
    return end >= text.length || text[end] == '\n'
}
