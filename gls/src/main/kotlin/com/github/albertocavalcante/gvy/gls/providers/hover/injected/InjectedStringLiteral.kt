// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.injected

private const val RADIX_HEX = 16
private const val UNICODE_ESCAPE_DIGITS = 4
private const val TRIPLE_QUOTE_LEN = 3
private const val DOLLAR_SLASHY_DELIM_LEN = 2

internal enum class StringDelimiterKind(val open: String, val close: String) {
    TRIPLE_SINGLE("'''", "'''"),
    TRIPLE_DOUBLE("\"\"\"", "\"\"\""),
    DOLLAR_SLASHY("$/", "/$"),
    SINGLE("'", "'"),
    DOUBLE("\"", "\""),
    SLASHY("/", "/"),
    ;

    val openLength: Int get() = open.length
    val closeLength: Int get() = close.length
}

/**
 * Bounded metadata for a located Groovy string literal without eagerly copying its full content.
 */
internal data class ExtractedStringLiteral(val start: Int, val end: Int, val delimiter: StringDelimiterKind) {
    val innerStart: Int get() = start + delimiter.openLength
    val innerEnd: Int get() = end - delimiter.closeLength
    val rawInnerLength: Int get() = (innerEnd - innerStart).coerceAtLeast(0)

    fun unescapedContent(source: String): String =
        unescapeGroovyString(source.substring(innerStart, innerEnd), delimiter)
}

internal fun extractEnclosingStringLiteral(context: InjectedHoverContext): ExtractedStringLiteral? {
    if (context.hasLexerTokenInfo) {
        val span = context.enclosingStringRange ?: return null
        return classifyRange(context.sourceText, span.first, span.last + 1)
    }
    val found = scanForEnclosingLiteral(context.sourceText, context.utf16Offset) ?: return null
    return found.takeUnless { hasUnescapedInterpolation(context.sourceText, it) }
}

internal fun extractStringLiteralAt(context: InjectedHoverContext, start: Int): ExtractedStringLiteral? {
    val source = context.sourceText
    if (start !in source.indices) return null
    return if (context.hasLexerTokenInfo) {
        val span = context.stringLiteralRangeAt?.invoke(start)
        if (span != null && span.first == start) classifyRange(source, span.first, span.last + 1) else null
    } else {
        scanLiteralEnd(source, start)
            ?.let { end -> classifyRange(source, start, end) }
            ?.takeUnless { hasUnescapedInterpolation(source, it) }
    }
}

internal fun isCodeOffset(context: InjectedHoverContext, offset: Int): Boolean {
    if (offset !in context.sourceText.indices) return false
    if (context.hasLexerTokenInfo) return context.isCodeAt(offset)
    return !isInsideCommentFallback(context.sourceText, offset)
}

internal fun sliceBoundedPreview(source: String, start: Int, end: Int, maxLength: Int): String {
    val safeStart = start.coerceIn(0, source.length)
    val safeEnd = end.coerceIn(safeStart, source.length)
    var from = safeStart
    while (from < safeEnd && source[from].isWhitespace()) from++
    var to = safeEnd
    while (to > from && source[to - 1].isWhitespace()) to--
    val length = to - from
    return if (length > maxLength) {
        "${source.substring(from, from + maxLength)}…"
    } else {
        source.substring(from, to)
    }
}

internal fun unescapeGroovyString(content: String, delimiter: StringDelimiterKind): String =
    GroovyStringUnescaper.unescape(content, delimiter)

private fun classifyRange(source: String, start: Int, end: Int): ExtractedStringLiteral? {
    if (start < 0 || end > source.length || start >= end) return null
    val length = end - start
    val delimiter = StringDelimiterKind.entries.firstOrNull { kind ->
        val minLength = kind.openLength + kind.closeLength
        val matchesEnds = length >= minLength &&
            source.startsWith(kind.open, start) &&
            source.startsWith(kind.close, end - kind.closeLength)
        matchesEnds && (
            kind != StringDelimiterKind.SLASHY ||
                (!source.startsWith("//", start) && !source.startsWith("/*", start))
            )
    } ?: return null
    return ExtractedStringLiteral(start, end, delimiter)
}

private fun scanForEnclosingLiteral(source: String, targetOffset: Int): ExtractedStringLiteral? {
    if (targetOffset !in source.indices) return null
    var i = 0
    while (i < source.length) {
        val next = skipComment(source, i)
        if (next > i) {
            i = next
            continue
        }
        val literalEnd = scanLiteralAtCursor(source, i)
        if (literalEnd != null) {
            if (targetOffset in i until literalEnd) {
                return classifyRange(source, i, literalEnd)
            }
            i = literalEnd
        } else {
            i++
        }
    }
    return null
}

private fun isInsideCommentFallback(source: String, targetOffset: Int): Boolean {
    var i = 0
    while (i <= targetOffset && i < source.length) {
        val afterComment = skipComment(source, i)
        if (afterComment > i) {
            if (targetOffset in i until afterComment) return true
            i = afterComment
            continue
        }
        val literalEnd = scanLiteralAtCursor(source, i)
        i = literalEnd ?: (i + 1)
    }
    return false
}

private fun skipComment(source: String, index: Int): Int = when {
    source.startsWith("//", index) -> source.indexOf('\n', index).let { if (it < 0) source.length else it }
    source.startsWith("/*", index) -> source.indexOf("*/", index + 2).let { if (it < 0) source.length else it + 2 }
    else -> index
}

private fun scanLiteralAtCursor(source: String, index: Int): Int? = when {
    source.startsWith("'''", index) -> scanTripleQuotedEnd(source, index, "'''")
    source.startsWith("\"\"\"", index) -> scanTripleQuotedEnd(source, index, "\"\"\"")
    source.startsWith("$/", index) -> scanDollarSlashyEnd(source, index)
    source[index] == '\'' || source[index] == '"' -> scanSingleLineQuotedEnd(source, index, source[index])
    source[index] == '/' && canStartSlashyAt(source, index) -> scanSlashyEnd(source, index)
    else -> null
}

private fun scanLiteralEnd(source: String, index: Int): Int? = when {
    source.startsWith("'''", index) -> scanTripleQuotedEnd(source, index, "'''")
    source.startsWith("\"\"\"", index) -> scanTripleQuotedEnd(source, index, "\"\"\"")
    source.startsWith("$/", index) -> scanDollarSlashyEnd(source, index)
    source[index] == '\'' || source[index] == '"' -> scanSingleLineQuotedEnd(source, index, source[index])
    source[index] == '/' && !source.startsWith("//", index) && !source.startsWith("/*", index) ->
        scanSlashyEnd(source, index)
    else -> null
}

private fun canStartSlashyAt(source: String, index: Int): Boolean {
    if (source.startsWith("//", index) || source.startsWith("/*", index)) return false
    var prev = index - 1
    while (prev >= 0 && (source[prev] == ' ' || source[prev] == '\t')) prev--
    if (prev < 0) return true
    val ch = source[prev]
    return ch !in setOf(')', ']', '}') && !Character.isJavaIdentifierPart(ch)
}

private fun scanSingleLineQuotedEnd(source: String, start: Int, quote: Char): Int? {
    var i = start + 1
    while (i < source.length) {
        when (source[i]) {
            '\\' -> i += 2
            quote -> return i + 1
            '\n', '\r' -> return null
            else -> i++
        }
    }
    return null
}

private fun scanTripleQuotedEnd(source: String, start: Int, closer: String): Int? {
    var i = start + TRIPLE_QUOTE_LEN
    while (i < source.length) {
        when {
            source[i] == '\\' -> i += 2
            source.startsWith(closer, i) -> return i + TRIPLE_QUOTE_LEN
            else -> i++
        }
    }
    return null
}

private fun scanSlashyEnd(source: String, start: Int): Int? {
    var i = start + 1
    while (i < source.length) {
        when {
            // In Groovy slashy strings, only `\/` escapes the delimiter; `\\` stays two literal backslashes.
            source[i] == '\\' && source.getOrNull(i + 1) == '/' -> i += 2
            source[i] == '/' -> return i + 1
            else -> i++
        }
    }
    return null
}

private fun scanDollarSlashyEnd(source: String, start: Int): Int? {
    var i = start + DOLLAR_SLASHY_DELIM_LEN
    while (i < source.length) {
        when {
            source.startsWith("$$", i) || source.startsWith("$/", i) -> i += DOLLAR_SLASHY_DELIM_LEN
            source.startsWith("/$", i) -> return i + DOLLAR_SLASHY_DELIM_LEN
            else -> i++
        }
    }
    return null
}

private fun hasUnescapedInterpolation(source: String, literal: ExtractedStringLiteral): Boolean {
    if (literal.delimiter == StringDelimiterKind.SINGLE || literal.delimiter == StringDelimiterKind.TRIPLE_SINGLE) {
        return false
    }
    var i = literal.innerStart
    val limit = literal.innerEnd
    while (i < limit) {
        val step = interpolationEscapeStep(source, i, limit, literal.delimiter)
        if (step > 0) {
            i += step
        } else if (source[i] == '$' && isInterpolationStart(source, i + 1, limit)) {
            return true
        } else {
            i++
        }
    }
    return false
}

private fun interpolationEscapeStep(source: String, i: Int, limit: Int, delimiter: StringDelimiterKind): Int {
    if (i + 1 >= limit) return 0
    val ch = source[i]
    val next = source[i + 1]
    return when (delimiter) {
        StringDelimiterKind.DOLLAR_SLASHY -> if (ch == '$' && (next == '$' || next == '/')) 2 else 0
        StringDelimiterKind.SLASHY -> if (ch == '\\' && (next == '/' || next == '$')) 2 else 0
        else -> if (ch == '\\') 2 else 0
    }
}

private fun isInterpolationStart(source: String, nextIndex: Int, limit: Int): Boolean {
    if (nextIndex >= limit) return false
    val ch = source[nextIndex]
    return ch == '{' || Character.isJavaIdentifierStart(ch)
}

private object GroovyStringUnescaper {
    private val SIMPLE_ESCAPES = mapOf(
        '\\' to '\\',
        '\'' to '\'',
        '"' to '"',
        '/' to '/',
        'n' to '\n',
        'r' to '\r',
        't' to '\t',
        'b' to '\b',
        'f' to '\u000C',
    )

    fun unescape(content: String, delimiter: StringDelimiterKind): String = when (delimiter) {
        StringDelimiterKind.SLASHY -> unescapeSlashy(content)
        StringDelimiterKind.DOLLAR_SLASHY -> unescapeDollarSlashy(content)
        StringDelimiterKind.SINGLE,
        StringDelimiterKind.DOUBLE,
        StringDelimiterKind.TRIPLE_SINGLE,
        StringDelimiterKind.TRIPLE_DOUBLE,
        -> unescapeQuoted(content, delimiter)
    }

    private fun unescapeSlashy(content: String): String = buildString(content.length) {
        var i = 0
        while (i < content.length) {
            if (content[i] == '\\' && content.getOrNull(i + 1) == '/') {
                append('/')
                i += 2
            } else {
                append(content[i])
                i++
            }
        }
    }

    private fun unescapeDollarSlashy(content: String): String = buildString(content.length) {
        var i = 0
        while (i < content.length) {
            val next = content.getOrNull(i + 1)
            val isEscape = content[i] == '$' && (next == '$' || next == '/')
            if (isEscape) {
                append(next)
                i += 2
            } else {
                append(content[i])
                i++
            }
        }
    }

    private fun unescapeQuoted(content: String, delimiter: StringDelimiterKind): String = buildString(content.length) {
        var i = 0
        while (i < content.length) {
            if (content[i] == '\\' && i + 1 < content.length) {
                i = appendEscapedChar(content, i, delimiter)
            } else {
                append(content[i])
                i++
            }
        }
    }

    private fun StringBuilder.appendEscapedChar(
        content: String,
        slashIndex: Int,
        delimiter: StringDelimiterKind,
    ): Int {
        val next = content[slashIndex + 1]
        val isTriple = delimiter == StringDelimiterKind.TRIPLE_SINGLE || delimiter == StringDelimiterKind.TRIPLE_DOUBLE
        if (isTriple && (next == '\n' || next == '\r')) {
            val crlf = next == '\r' && content.getOrNull(slashIndex + 2) == '\n'
            return slashIndex + if (crlf) TRIPLE_QUOTE_LEN else 2
        }
        if (next == 'u') return appendUnicodeEscape(content, slashIndex)

        val allowsDollar = delimiter == StringDelimiterKind.DOUBLE || delimiter == StringDelimiterKind.TRIPLE_DOUBLE
        val mapped = if (next == '$' && allowsDollar) '$' else SIMPLE_ESCAPES[next]
        if (mapped != null) append(mapped) else append('\\').append(next)
        return slashIndex + 2
    }

    private fun StringBuilder.appendUnicodeEscape(content: String, slashIndex: Int): Int {
        val hexStart = slashIndex + 2
        val hexEnd = hexStart + UNICODE_ESCAPE_DIGITS
        val codePoint =
            if (hexEnd <= content.length) content.substring(hexStart, hexEnd).toIntOrNull(RADIX_HEX) else null
        return if (codePoint != null) {
            append(codePoint.toChar())
            hexEnd
        } else {
            append("\\u")
            hexStart
        }
    }
}
