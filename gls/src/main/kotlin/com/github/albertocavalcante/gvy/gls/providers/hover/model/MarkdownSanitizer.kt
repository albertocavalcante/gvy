// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

private val FENCE_OPEN_REGEX = Regex("""^[ ]{0,3}(`{3,}|~{3,})([^\n]*)$""")
private val RAW_HTML_TAG_REGEX = Regex("""<(/?[a-zA-Z][^>\n]*)>""")
private val REFERENCE_LINK_DEF_REGEX = Regex(
    """(?m)^[ ]{0,3}\[([^\]\n]+)]:[ \t]*(?:\n[ \t]*)?(<[^>\n]*>|\S+)""" +
        """(?:[ \t]+(?:"[^"\n]*"|'[^'\n]*'|\([^)\n]*\)))?[ \t]*$""",
)

/**
 * Compiler-free Markdown sanitizer for untrusted hover text.
 *
 * Preserves fenced code blocks and arbitrary multi-backtick inline code spans while neutralizing:
 * - inline links with unsafe schemes (including even-backslash prefixes, multiline destinations,
 *   angle-bracket destinations, and HTML-entity or backslash-obfuscated schemes)
 * - reference-style link definitions pointing to unsafe schemes
 * - unescaped raw HTML tags outside code spans
 */
internal object MarkdownSanitizer {

    fun sanitizeProse(text: String): String {
        val normalized = CodeFence.normalizeLineEndings(text)
        return transformOutsideCodeFences(normalized) { prose ->
            val withoutUnsafeRefDefs = neutralizeReferenceLinkDefinitions(prose)
            val withoutUnsafeLinks = neutralizeInlineLinks(withoutUnsafeRefDefs, keepSafeAsMarkdown = true)
            transformOutsideInlineCode(withoutUnsafeLinks) { segment ->
                escapeUnescapedHtmlTags(segment)
            }
        }
    }

    fun sanitizeBand1Markdown(text: String): String {
        val singleLine = CodeFence.normalizeLineEndings(text).replace('\n', ' ').trim()
        val withoutLinks = neutralizeInlineLinks(singleLine, keepSafeAsMarkdown = false)
        val escapedHtml = escapeUnescapedHtmlTags(withoutLinks)
        return buildString(escapedHtml.length) {
            for (ch in escapedHtml) {
                if (ch == '`' || ch == '*') append('\\')
                append(ch)
            }
        }
    }

    fun sanitizePlainLabel(text: String): String {
        val singleLine = CodeFence.normalizeLineEndings(text).replace('\n', ' ').trim()
        val withoutLinks = neutralizeInlineLinks(singleLine, keepSafeAsMarkdown = false)
        return stripInlineCodeSpans(withoutLinks)
    }

    fun neutralizeLinksForPlainText(text: String): String {
        val withoutUnsafeRefDefs = neutralizeReferenceLinkDefinitions(text)
        return neutralizeInlineLinks(withoutUnsafeRefDefs, keepSafeAsMarkdown = false)
    }

    fun stripInlineCodeSpans(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val span = matchInlineCodeSpan(text, i)
            if (span != null) {
                out.append(trimCodeSpanPadding(text.substring(span.contentStart, span.contentEnd)))
                i = span.endExclusive
            } else {
                out.append(text[i])
                i++
            }
        }
        return out.toString()
    }

    private fun neutralizeReferenceLinkDefinitions(text: String): String =
        REFERENCE_LINK_DEF_REGEX.replace(text) { match ->
            if (isEscaped(text, match.range.first)) return@replace match.value
            val dest = match.groupValues[2]
            if (isAllowedLinkDestination(dest)) match.value else match.groupValues[1]
        }

    private fun transformOutsideCodeFences(text: String, transform: (String) -> String): String {
        val result = mutableListOf<String>()
        val proseBuffer = mutableListOf<String>()
        var openFenceChar: Char? = null
        var openFenceLen = 0

        for (line in text.lines()) {
            val match = FENCE_OPEN_REGEX.matchEntire(line)
            if (openFenceChar != null) {
                result += line
                if (closesFenceLine(match, openFenceChar, openFenceLen)) {
                    openFenceChar = null
                    openFenceLen = 0
                }
            } else if (opensFenceLine(match)) {
                if (proseBuffer.isNotEmpty()) {
                    result += transform(proseBuffer.joinToString("\n"))
                    proseBuffer.clear()
                }
                val fenceRun = requireNotNull(match).groupValues[1]
                openFenceChar = fenceRun[0]
                openFenceLen = fenceRun.length
                result += line
            } else {
                proseBuffer += line
            }
        }
        if (proseBuffer.isNotEmpty()) {
            result += transform(proseBuffer.joinToString("\n"))
        }
        return result.joinToString("\n")
    }

    internal fun transformOutsideInlineCode(text: String, transform: (String) -> String): String {
        val out = StringBuilder(text.length)
        var proseStart = 0
        var i = 0
        while (i < text.length) {
            val span = matchInlineCodeSpan(text, i)
            if (span != null) {
                if (proseStart < i) out.append(transform(text.substring(proseStart, i)))
                out.append(text, i, span.endExclusive)
                i = span.endExclusive
                proseStart = i
            } else if (text[i] == '`') {
                i += countRun(text, i, '`')
            } else {
                i++
            }
        }
        if (proseStart < text.length) out.append(transform(text.substring(proseStart)))
        return out.toString()
    }

    private fun neutralizeInlineLinks(
        text: String,
        keepSafeAsMarkdown: Boolean,
        preserveCodeSpans: Boolean = keepSafeAsMarkdown,
    ): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            if (preserveCodeSpans && text[i] == '`') {
                i = appendCodeSpanOrBacktickRun(out, text, i)
                continue
            }
            val parsed = if (text[i] == '[' && !isEscaped(text, i)) parseInlineLink(text, i) else null
            if (parsed != null) {
                out.append(renderSanitizedLink(parsed, keepSafeAsMarkdown, preserveCodeSpans))
                i = parsed.endExclusive
            } else {
                out.append(text[i])
                i++
            }
        }
        return out.toString()
    }

    private fun renderSanitizedLink(
        parsed: ParsedLink,
        keepSafeAsMarkdown: Boolean,
        preserveCodeSpans: Boolean,
    ): String {
        val dest = extractUnwrappedDestination(parsed.rawTarget)
        val safe = isAllowedLinkDestination(dest)
        val safeLabel = if ('[' in parsed.label) {
            neutralizeInlineLinks(parsed.label, keepSafeAsMarkdown = false, preserveCodeSpans = preserveCodeSpans)
        } else {
            parsed.label
        }
        return when {
            safe && keepSafeAsMarkdown -> "[$safeLabel](${parsed.rawTarget})"
            safe && CodeFence.isSafeExternalUrl(dest) -> "$safeLabel ($dest)"
            else -> safeLabel
        }
    }

    private fun appendCodeSpanOrBacktickRun(out: StringBuilder, text: String, start: Int): Int {
        val codeSpan = matchInlineCodeSpan(text, start)
        val end = codeSpan?.endExclusive ?: (start + countRun(text, start, '`'))
        out.append(text, start, end)
        return end
    }

    private fun escapeUnescapedHtmlTags(text: String): String = RAW_HTML_TAG_REGEX.replace(text) { match ->
        if (isEscaped(text, match.range.first)) match.value else "&lt;${match.groupValues[1]}&gt;"
    }
}

private fun trimCodeSpanPadding(inner: String): String {
    val hasOuterSpaces = inner.length >= 2 && inner.startsWith(' ') && inner.endsWith(' ')
    return if (hasOuterSpaces && inner.isNotBlank()) inner.substring(1, inner.length - 1) else inner
}

internal fun matchFenceLine(line: String): MatchResult? = FENCE_OPEN_REGEX.matchEntire(line)

internal fun opensFenceLine(match: MatchResult?): Boolean {
    if (match == null) return false
    val fenceRun = match.groupValues[1]
    val infoString = match.groupValues[2]
    // CommonMark §4.5: backtick code fence info strings cannot contain backticks.
    return fenceRun[0] != '`' || '`' !in infoString
}

internal fun closesFenceLine(match: MatchResult?, openFenceChar: Char, openFenceLen: Int): Boolean {
    val fenceRun = match?.groupValues?.get(1) ?: return false
    val trailing = match.groupValues[2].trim()
    return fenceRun[0] == openFenceChar && fenceRun.length >= openFenceLen && trailing.isEmpty()
}
