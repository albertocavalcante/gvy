// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

private const val MAX_UNICODE_CODE_POINT = 0x10FFFF
private const val HEX_RADIX = 16
private const val DECIMAL_RADIX = 10
private const val GROUP_NAMED_ENTITY = 3
private const val ASCII_PUNCTUATION = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"

private val HTML_ENTITY_REGEX = Regex("""&(?:#([0-9]+)|#[xX]([0-9a-fA-F]+)|([a-zA-Z]+));""")
private val NAMED_SCHEME_ENTITIES = mapOf(
    "colon" to ":",
    "tab" to "\t",
    "newline" to "\n",
    "amp" to "&",
    "lt" to "<",
    "gt" to ">",
)

internal data class CodeSpanMatch(val contentStart: Int, val contentEnd: Int, val endExclusive: Int)

internal data class ParsedLink(
    val label: String,
    val rawTarget: String,
    val original: String,
    val endExclusive: Int,
)

internal fun matchInlineCodeSpan(text: String, start: Int): CodeSpanMatch? {
    if (text[start] != '`' || isEscaped(text, start)) return null
    val tickCount = countRun(text, start, '`')
    val contentStart = start + tickCount
    val closeIndex = findClosingBackticks(text, contentStart, tickCount)
    if (closeIndex == -1) return null
    return CodeSpanMatch(contentStart, closeIndex, closeIndex + tickCount)
}

internal fun isAllowedLinkDestination(rawDest: String): Boolean {
    val trimmed = rawDest.trim()
    val unwrapped = if (trimmed.startsWith('<') && trimmed.endsWith('>') && trimmed.length >= 2) {
        trimmed.substring(1, trimmed.length - 1).trim()
    } else {
        trimmed
    }
    if (unwrapped.isEmpty()) return false
    val decoded = decodeDestinationForSchemeCheck(unwrapped)
    if (decoded.contains(':')) {
        return CodeFence.isSafeExternalUrl(unwrapped) && CodeFence.isSafeExternalUrl(decoded)
    }
    return true
}

internal fun parseInlineLink(text: String, openBracket: Int): ParsedLink? {
    val closeBracket = findMatchingBracket(text, openBracket) ?: return null
    val openParen = closeBracket + 1
    if (openParen >= text.length || text[openParen] != '(') return null
    val closeParen = findClosingParen(text, openParen) ?: return null
    val label = text.substring(openBracket + 1, closeBracket)
    val rawTarget = text.substring(openParen + 1, closeParen)
    val endExclusive = closeParen + 1
    return ParsedLink(label, rawTarget, text.substring(openBracket, endExclusive), endExclusive)
}

internal fun extractUnwrappedDestination(rawTarget: String): String {
    val trimmed = rawTarget.trim()
    if (trimmed.startsWith('<')) {
        val end = trimmed.indexOf('>')
        return if (end != -1) trimmed.substring(1, end).trim() else trimmed
    }
    val ws = trimmed.indexOfFirst { it.isWhitespace() }
    return if (ws != -1) trimmed.substring(0, ws) else trimmed
}

internal fun sanitizeSafeLinkTarget(rawTarget: String, dest: String): String {
    val trimmedStart = rawTarget.trimStart()
    if (!trimmedStart.startsWith('<')) return rawTarget
    val closeAngle = trimmedStart.indexOf('>')
    if (closeAngle == -1) return rawTarget
    val escapedDest = dest.replace("(", "%28").replace(")", "%29")
    val trailing = trimmedStart.substring(closeAngle + 1)
    return "$escapedDest$trailing"
}

internal fun isEscaped(text: String, index: Int): Boolean {
    var backslashes = 0
    var i = index - 1
    while (i >= 0 && text[i] == '\\') {
        backslashes++
        i--
    }
    return backslashes % 2 == 1
}

internal fun countRun(text: String, start: Int, target: Char): Int {
    var i = start
    while (i < text.length && text[i] == target) i++
    return i - start
}

internal fun skipAngleBracketDest(text: String, start: Int): Int? {
    var i = start
    while (i < text.length && text[i].isWhitespace()) i++
    if (i >= text.length || text[i] != '<') return i
    i++
    while (i < text.length && text[i] != '>' && text[i] != '\n') {
        i += if (text[i] == '\\' && i + 1 < text.length) 2 else 1
    }
    return if (i < text.length && text[i] == '>') i + 1 else null
}

private fun findMatchingBracket(text: String, openBracket: Int): Int? {
    var depth = 0
    var i = openBracket
    while (i < text.length) {
        val span = matchInlineCodeSpan(text, i)
        if (span != null) {
            i = span.endExclusive
            continue
        }
        val ch = text[i]
        val unescaped = !isEscaped(text, i)
        if (unescaped && ch == '[') depth++
        if (unescaped && ch == ']') {
            depth--
            if (depth == 0) return i
        }
        i++
    }
    return null
}

private fun findClosingParen(text: String, openParen: Int): Int? {
    var i = skipAngleBracketDest(text, openParen + 1) ?: return null
    var parenDepth = 1
    var quoteChar: Char? = null
    while (i < text.length) {
        val ch = text[i]
        val unescaped = !isEscaped(text, i)
        when {
            quoteChar != null -> if (unescaped && ch == quoteChar) quoteChar = null
            unescaped && isQuotedTitleStart(text, i, openParen) -> quoteChar = ch
            unescaped && ch == '(' -> parenDepth++
            unescaped && ch == ')' -> {
                parenDepth--
                if (parenDepth == 0) return i
            }
        }
        i++
    }
    return null
}

private fun isQuotedTitleStart(text: String, index: Int, openParen: Int): Boolean {
    val ch = text[index]
    return (ch == '"' || ch == '\'') && index > openParen + 1 && text[index - 1].isWhitespace()
}

private fun decodeDestinationForSchemeCheck(raw: String): String {
    val entitiesDecoded = HTML_ENTITY_REGEX.replace(raw, ::decodeEntityMatch)
    return buildString(entitiesDecoded.length) {
        var i = 0
        while (i < entitiesDecoded.length) {
            val ch = entitiesDecoded[i]
            val next = entitiesDecoded.getOrNull(i + 1)
            if (ch == '\\' && next != null && next in ASCII_PUNCTUATION) {
                append(next)
                i += 2
            } else {
                if (!ch.isISOControl() && !ch.isWhitespace()) append(ch)
                i++
            }
        }
    }
}

private fun decodeEntityMatch(match: MatchResult): String {
    val dec = match.groupValues[1]
    val hex = match.groupValues[2]
    val named = match.groupValues[GROUP_NAMED_ENTITY]
    val codePoint = when {
        dec.isNotEmpty() -> dec.toIntOrNull(DECIMAL_RADIX)
        hex.isNotEmpty() -> hex.toIntOrNull(HEX_RADIX)
        else -> null
    }
    return when {
        codePoint != null && codePoint in 1..MAX_UNICODE_CODE_POINT -> String(Character.toChars(codePoint))
        named.isNotEmpty() -> NAMED_SCHEME_ENTITIES[named.lowercase()] ?: match.value
        else -> match.value
    }
}

private fun findClosingBackticks(text: String, start: Int, expectedCount: Int): Int {
    var i = start
    while (i < text.length) {
        if (text[i] == '`') {
            val run = countRun(text, i, '`')
            if (run == expectedCount) return i
            i += run
        } else {
            i++
        }
    }
    return -1
}
