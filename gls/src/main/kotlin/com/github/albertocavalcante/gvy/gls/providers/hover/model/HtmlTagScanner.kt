// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

private const val MAX_UNICODE_CODE_POINT = 0x10FFFF
private const val MIN_PRINTABLE_ASCII = 0x20
private const val MAX_TAG_SCAN_LENGTH = 512
private const val MAX_ENTITY_LENGTH = 12
private const val HEX_RADIX = 16
private const val DECIMAL_RADIX = 10
private const val COMMENT_OPEN_MARKER_LEN = 4
private const val COMMENT_CLOSE_MARKER_LEN = 3
private val ATTACHED_GENERIC_PREV_CHARS = setOf('_', '$', ']')
private val ANY_GENERIC_PREV_CHARS = setOf('_', '$', ']', '\n', '(', ',', '<')

private val NAMED_ENTITIES = mapOf(
    "amp" to "&",
    "lt" to "<",
    "gt" to ">",
    "quot" to "\"",
    "apos" to "'",
    "nbsp" to " ",
    "ndash" to "\u2013",
    "mdash" to "\u2014",
    "hellip" to "\u2026",
    "copy" to "\u00A9",
    "trade" to "\u2122",
    "reg" to "\u00AE",
)

internal val DANGEROUS_HTML_TAGS = setOf("script", "style", "iframe", "object", "embed")

internal val HEADING_HTML_TAGS = setOf("h1", "h2", "h3", "h4", "h5", "h6")

internal val INLINE_CODE_HTML_TAGS = setOf("code", "tt", "kbd", "samp")

internal val BOLD_HTML_TAGS = setOf("b", "strong")

internal val ITALIC_HTML_TAGS = setOf("i", "em", "var", "cite", "dfn")

internal val BLOCK_CONTAINER_HTML_TAGS = setOf(
    "div", "section", "article", "aside", "header", "footer", "main", "nav",
    "figure", "figcaption", "dl", "table", "thead", "tbody", "tfoot",
    "caption", "colgroup", "details", "summary", "address", "center",
    "form", "fieldset", "legend",
)

private val VOID_HTML_TAGS = setOf(
    "br", "hr", "img", "input", "meta", "link", "area", "base",
    "col", "source", "track", "wbr", "embed", "param",
)

private val BENIGN_INLINE_HTML_TAGS = setOf(
    "span", "small", "big", "sub", "sup", "u", "s", "del", "ins", "mark",
    "abbr", "q", "bdi", "bdo", "data", "time", "font", "label", "button",
    "select", "option", "textarea", "nobr",
)

private val STRUCTURAL_HTML_TAGS = setOf(
    "p", "pre", "blockquote", "ul", "ol", "li", "a", "dt", "dd", "tr", "td", "th",
)

internal val KNOWN_HTML_TAGS: Set<String> = DANGEROUS_HTML_TAGS +
    HEADING_HTML_TAGS +
    INLINE_CODE_HTML_TAGS +
    BOLD_HTML_TAGS +
    ITALIC_HTML_TAGS +
    BLOCK_CONTAINER_HTML_TAGS +
    VOID_HTML_TAGS +
    BENIGN_INLINE_HTML_TAGS +
    STRUCTURAL_HTML_TAGS

internal data class ParsedHtmlTag(
    val name: String,
    val rawName: String,
    val isClosing: Boolean,
    val isSelfClosing: Boolean,
    val attributes: String,
    val endExclusive: Int,
)

internal data class DecodedEntity(val text: String, val endExclusive: Int)

/**
 * Parses a recognized HTML tag starting at [start], or returns null for Groovy generics (`List<String>`,
 * `List<Object>`, `Map<K, V>`, `Pair<A, B>`) and malformed angle brackets.
 */
@Suppress("ReturnCount", "CyclomaticComplexMethod")
internal fun parseHtmlTagAt(text: String, start: Int): ParsedHtmlTag? {
    if (start >= text.length || text[start] != '<') return null
    val isClosing = text.getOrNull(start + 1) == '/'
    val nameStart = start + if (isClosing) 2 else 1
    val nameEnd = readHtmlTagNameEnd(text, nameStart)
    if (nameEnd == nameStart) return null

    val rawName = text.substring(nameStart, nameEnd)
    val lowerName = rawName.lowercase()
    if (lowerName !in KNOWN_HTML_TAGS) return null

    val isDangerous = lowerName in DANGEROUS_HTML_TAGS
    val closeIndex = findTagCloseIndex(text, nameEnd, allowUnlimitedLength = isDangerous)
    if (closeIndex == null) {
        return if (isDangerous && !isClosing && !looksLikeGroovyGeneric(text, start, rawName, "")) {
            ParsedHtmlTag(lowerName, rawName, false, lowerName in VOID_HTML_TAGS, "", text.length)
        } else {
            null
        }
    }

    val rawAttrs = text.substring(nameEnd, closeIndex)
    if (!isValidHtmlAttributes(rawAttrs, isClosing, allowCommas = isDangerous)) return null

    val trimmedAttrs = rawAttrs.trim()
    val slashClosed = trimmedAttrs.endsWith('/')
    val attributes = if (slashClosed) trimmedAttrs.dropLast(1).trim() else trimmedAttrs
    if (!isClosing && looksLikeGroovyGeneric(text, start, rawName, attributes)) return null

    val effectiveSelfClosing = if (isDangerous) {
        lowerName in VOID_HTML_TAGS
    } else {
        slashClosed || lowerName in VOID_HTML_TAGS
    }
    return ParsedHtmlTag(
        name = lowerName,
        rawName = rawName,
        isClosing = isClosing,
        isSelfClosing = effectiveSelfClosing,
        attributes = attributes,
        endExclusive = closeIndex + 1,
    )
}

/**
 * Strips only recognized non-generic HTML tags from [text], preserving Groovy generics (`List<String>`,
 * `Map<String, Object>`) and comparison operators (`a<b && c>d`) verbatim.
 */
internal fun stripKnownHtmlTags(text: String): String {
    if ('<' !in text) return text
    val out = StringBuilder(text.length)
    var pos = 0
    while (pos < text.length) {
        val tag = if (text[pos] == '<') parseHtmlTagAt(text, pos) else null
        if (tag == null) {
            out.append(text[pos])
            pos++
        } else if (tag.name in DANGEROUS_HTML_TAGS && !tag.isClosing && !tag.isSelfClosing) {
            pos = findRawBlockCloseEnd(text, tag.endExclusive, tag.name)
        } else {
            pos = tag.endExclusive
        }
    }
    return out.toString()
}

/**
 * Finds the matching closing tag `</tagName>` respecting nested tags of the same name,
 * while skipping HTML comments (`<!-- ... -->`) and Markdown-escaped angle brackets (`\<...`).
 * Returns a pair of `(innerEndExclusive, afterClosingTag)` or null if unclosed.
 */
@Suppress("LoopWithTooManyJumpStatements")
internal fun findMatchingCloseTag(text: String, contentStart: Int, tagName: String): Pair<Int, Int>? {
    var depth = 1
    var pos = contentStart
    while (pos < text.length) {
        val nextLt = text.indexOf('<', pos)
        if (nextLt < 0) return null
        if (isEscaped(text, nextLt)) {
            pos = nextLt + 1
            continue
        }
        val afterComment = skipHtmlCommentAt(text, nextLt)
        if (afterComment != null) {
            pos = afterComment
            continue
        }
        val tag = parseHtmlTagAt(text, nextLt)
        if (tag == null || tag.name != tagName) {
            pos = nextLt + 1
            continue
        }
        depth = when {
            tag.isClosing -> depth - 1
            tag.isSelfClosing -> depth
            else -> depth + 1
        }
        if (depth == 0) return nextLt to tag.endExclusive
        pos = tag.endExclusive
    }
    return null
}

/**
 * If an unescaped HTML comment starts at [pos], returns the index immediately after `-->` (or [text.length]
 * if unclosed); otherwise returns null.
 */
internal fun skipHtmlCommentAt(text: String, pos: Int): Int? {
    if (!text.startsWith("<!--", pos) || isEscaped(text, pos)) return null
    val close = text.indexOf("-->", pos + COMMENT_OPEN_MARKER_LEN)
    return if (close >= 0) close + COMMENT_CLOSE_MARKER_LEN else text.length
}

/**
 * Finds the end of a dangerous raw-text block (`<script>`, `<style>`, `<iframe>`, `<object>`, `<embed>`)
 * case-insensitively without parsing inner JS/CSS angle brackets as nested HTML tags.
 */
internal fun findRawBlockCloseEnd(text: String, contentStart: Int, tagName: String): Int {
    val needle = "</$tagName"
    var pos = contentStart
    while (pos < text.length) {
        val idx = text.indexOf(needle, pos, ignoreCase = true)
        if (idx < 0) return text.length
        val afterName = idx + needle.length
        if (afterName < text.length && (text[afterName] == '>' || text[afterName].isWhitespace())) {
            val closeGt = text.indexOf('>', afterName)
            if (closeGt >= 0) return closeGt + 1
        }
        pos = idx + 1
    }
    return text.length
}

/**
 * Extracts and entity-decodes the real `href` attribute from raw HTML tag attributes using a single-pass
 * attribute scanner (ignoring `data-href` and `href=` substrings inside other quoted attribute values).
 */
@Suppress("ReturnCount")
internal fun extractHrefAttribute(attributes: String): String? {
    var pos = 0
    while (pos < attributes.length) {
        pos = skipSpaces(attributes, pos)
        if (pos >= attributes.length) return null
        val nameStart = pos
        while (pos < attributes.length && !attributes[pos].isWhitespace() && attributes[pos] != '=') {
            pos++
        }
        val name = attributes.substring(nameStart, pos)
        pos = skipSpaces(attributes, pos)
        if (pos >= attributes.length || attributes[pos] != '=') continue

        pos = skipSpaces(attributes, pos + 1)
        val (value, nextPos) = readAttributeValue(attributes, pos)
        if (name.equals("href", ignoreCase = true)) {
            return decodeHtmlEntities(value.trim())
        }
        pos = nextPos
    }
    return null
}

/**
 * Decodes HTML named and numeric entities in a single pass without double-decoding `&amp;lt;`.
 */
internal fun decodeHtmlEntities(text: String): String {
    if ('&' !in text) return text
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val decoded = if (text[i] == '&') decodeEntityAt(text, i) else null
        if (decoded != null) {
            out.append(decoded.text)
            i = decoded.endExclusive
        } else {
            out.append(text[i])
            i++
        }
    }
    return out.toString()
}

/**
 * Decodes a single HTML entity starting at [start], or returns null if not a recognized entity.
 */
@Suppress("ReturnCount")
internal fun decodeEntityAt(text: String, start: Int): DecodedEntity? {
    if (start >= text.length || text[start] != '&') return null
    val searchLimit = minOf(text.length, start + MAX_ENTITY_LENGTH + 1)
    var semi = -1
    for (idx in (start + 1) until searchLimit) {
        if (text[idx] == ';') {
            semi = idx
            break
        }
    }
    if (semi <= start + 1) return null
    val body = text.substring(start + 1, semi)
    val replacement = if (body.startsWith('#')) {
        decodeNumericEntity(body.substring(1))
    } else {
        NAMED_ENTITIES[body.lowercase()]
    } ?: return null
    return DecodedEntity(replacement, semi + 1)
}

/**
 * Finds the end index (exclusive) of a Javadoc inline tag `{@...}` starting at [start], or null if unclosed.
 */
internal fun findInlineJavadocTagEnd(text: String, start: Int): Int? {
    if (start + 1 >= text.length || text[start] != '{' || text[start + 1] != '@') return null
    var depth = 1
    var pos = start + 2
    while (pos < text.length && depth > 0) {
        when (text[pos]) {
            '{' -> depth++
            '}' -> depth--
        }
        pos++
    }
    return if (depth == 0) pos else null
}

private fun skipSpaces(text: String, start: Int): Int {
    var pos = start
    while (pos < text.length && text[pos].isWhitespace()) pos++
    return pos
}

private fun readAttributeValue(attributes: String, start: Int): Pair<String, Int> {
    if (start >= attributes.length) return "" to start
    val quote = attributes[start]
    if (quote == '"' || quote == '\'') {
        val end = attributes.indexOf(quote, start + 1)
        return if (end >= 0) {
            attributes.substring(start + 1, end) to (end + 1)
        } else {
            attributes.substring(start + 1) to attributes.length
        }
    }
    var end = start
    while (end < attributes.length && !attributes[end].isWhitespace()) end++
    return attributes.substring(start, end) to end
}

private fun readHtmlTagNameEnd(text: String, nameStart: Int): Int {
    var pos = nameStart
    while (pos < text.length && text[pos].isLetterOrDigit()) {
        pos++
    }
    return pos
}

private fun decodeNumericEntity(raw: String): String? {
    val codePoint = when {
        raw.startsWith("x", ignoreCase = true) -> raw.substring(1).toIntOrNull(HEX_RADIX)
        else -> raw.toIntOrNull(DECIMAL_RADIX)
    } ?: return null
    val valid = codePoint in MIN_PRINTABLE_ASCII..MAX_UNICODE_CODE_POINT ||
        codePoint == '\t'.code ||
        codePoint == '\n'.code
    val isSurrogate = codePoint in Character.MIN_SURROGATE.code..Character.MAX_SURROGATE.code
    if (!valid || isSurrogate) return null
    return String(Character.toChars(codePoint))
}

@Suppress("ReturnCount")
private fun findTagCloseIndex(text: String, start: Int, allowUnlimitedLength: Boolean): Int? {
    val limit = if (allowUnlimitedLength) text.length else (start + MAX_TAG_SCAN_LENGTH).coerceAtMost(text.length)
    var quote: Char? = null
    var pos = start
    while (pos < limit) {
        val ch = text[pos]
        when {
            quote != null -> if (ch == quote) quote = null
            ch == '"' || ch == '\'' -> quote = ch
            ch == '<' -> return null
            ch == '>' -> return pos
        }
        pos++
    }
    return null
}

private val ATTR_NAME_PUNCTUATION = setOf('-', '_', ':')

@Suppress("ReturnCount")
private fun isValidHtmlAttributes(rawAttrs: String, isClosing: Boolean, allowCommas: Boolean): Boolean {
    if (rawAttrs.isEmpty()) return true
    if (isClosing) return rawAttrs.isBlank()
    val first = rawAttrs[0]
    if (!first.isWhitespace() && first != '/') return false
    if (!allowCommas) return hasValidStandardAttributes(rawAttrs)
    var quote: Char? = null
    for (ch in rawAttrs) {
        quote = when {
            quote != null && ch == quote -> null
            quote != null -> quote
            ch == '"' || ch == '\'' -> ch
            else -> null
        }
    }
    return quote == null
}

@Suppress("ReturnCount")
private fun hasValidStandardAttributes(rawAttrs: String): Boolean {
    val trimmed = rawAttrs.trim().removeSuffix("/").trimEnd()
    var pos = 0
    while (pos < trimmed.length) {
        pos = skipSpaces(trimmed, pos)
        if (pos >= trimmed.length) return true
        // Every standard HTML attribute name must start with an ASCII letter (rejects `&&`, `||`, `(`, etc.).
        if (!trimmed[pos].isLetter()) return false
        while (pos < trimmed.length && (trimmed[pos].isLetterOrDigit() || trimmed[pos] in ATTR_NAME_PUNCTUATION)) {
            pos++
        }
        pos = skipSpaces(trimmed, pos)
        if (pos < trimmed.length && trimmed[pos] == '=') {
            pos = skipAttributeValue(trimmed, skipSpaces(trimmed, pos + 1)) ?: return false
        } else if (pos < trimmed.length && !trimmed[pos - 1].isWhitespace()) {
            return false
        }
    }
    return true
}

private fun skipAttributeValue(text: String, start: Int): Int? {
    if (start >= text.length) return null
    val quote = text[start]
    if (quote == '"' || quote == '\'') {
        val close = text.indexOf(quote, start + 1)
        return if (close >= 0) close + 1 else null
    }
    var pos = start
    while (pos < text.length && !text[pos].isWhitespace()) {
        if (text[pos] == ',') return null // Generics like `<A, B>` are never HTML attribute values
        pos++
    }
    return if (pos > start) pos else null
}

@Suppress("ReturnCount")
private fun looksLikeGroovyGeneric(text: String, tagStart: Int, rawName: String, attributes: String): Boolean {
    if (attributes.isNotEmpty() || !rawName[0].isUpperCase()) return false
    val hasLower = rawName.any { it.isLowerCase() }
    val directPrev = text.getOrNull(tagStart - 1)
    if (directPrev != null && (directPrev.isLetterOrDigit() || directPrev in ATTACHED_GENERIC_PREV_CHARS)) {
        // Directly attached generics (`List<Object>`, `List<T>`, `List<B>`) are always generics,
        // independent of any unrelated closing tag later in the document.
        return rawName.length == 1 || hasLower
    }
    // Space-separated or leading tags: NEVER treat single-letter or ALL-CAPS HTML tags (`<B>`, `<P>`,
    // `<I>`, `<CODE>`) as generics; only allow multi-character PascalCase (`List <Object>`, `<Object> foo()`).
    if (!hasLower) return false
    val lowerName = rawName.lowercase()
    if (lowerName in DANGEROUS_HTML_TAGS && hasClosingRawTag(text, tagStart + rawName.length + 1, lowerName)) {
        return false
    }
    var prevIdx = tagStart - 1
    while (prevIdx >= 0 && text[prevIdx] in " \t") prevIdx--
    val prev = text.getOrNull(prevIdx)
    return prev == null || prev.isLetterOrDigit() || prev in ANY_GENERIC_PREV_CHARS
}

private fun hasClosingRawTag(text: String, fromIndex: Int, lowerTagName: String): Boolean {
    if (fromIndex >= text.length) return false
    val needle = "</$lowerTagName"
    var pos = fromIndex
    while (pos < text.length) {
        val idx = text.indexOf(needle, pos, ignoreCase = true)
        if (idx < 0) return false
        val afterName = idx + needle.length
        if (afterName < text.length && (text[afterName] == '>' || text[afterName].isWhitespace())) {
            return text.indexOf('>', afterName) >= 0
        }
        pos = idx + 1
    }
    return false
}
