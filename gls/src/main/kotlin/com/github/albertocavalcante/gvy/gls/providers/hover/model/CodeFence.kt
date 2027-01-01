// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import java.net.URI
import java.net.URISyntaxException

private const val MIN_FENCE_LENGTH = 3
private const val MAX_DOC_PROSE_LINES = 6
private const val MAX_DOC_PROSE_CHARS = 450
private const val WORD_BREAK_LOOKBACK = 40

private val FENCE_LINE_REGEX = Regex("""^\s*(`{3,}|~{3,})([^\n]*)$""")
private val SPAN_TAG_REGEX = Regex("""</?span\b[^>]*>""", RegexOption.IGNORE_CASE)
private val BR_TAG_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
private val HEADING_PREFIX_REGEX = Regex("""^#{1,6}\s+""")
private val BLOCKQUOTE_PREFIX_REGEX = Regex("""^>\s?""")
private val HORIZONTAL_RULE_REGEX = Regex("""^\s*(?:-{3,}|\*{3,}|_{3,})\s*$""")
private val BOLD_ASTERISK_REGEX = Regex("""\*\*([^*\n]+)\*\*""")
private val BOLD_UNDERSCORE_REGEX = Regex("""(?<!\w)__([^_\n]+)__(?!\w)""")
private val ITALIC_ASTERISK_REGEX = Regex("""(?<!\*)\*(?!\s)([^*\n]+?)(?<!\s)\*(?!\*)""")
private val MULTIPLE_BLANK_LINES_REGEX = Regex("""\n{3,}""")

/**
 * Compiler-free utilities for safe Markdown code fencing, HTML escaping, URL validation, and plain-text rendering.
 */
object CodeFence {

    /**
     * Wraps [code] in a backtick fence strictly longer than any consecutive backtick run inside [code].
     */
    fun wrap(code: String, language: String = "groovy"): String {
        val normalized = normalizeLineEndings(code).trimEnd('\n')
        val fenceLength = maxOf(MIN_FENCE_LENGTH, longestBacktickRun(normalized) + 1)
        val fence = "`".repeat(fenceLength)
        return if (normalized.isEmpty()) {
            "$fence$language\n$fence"
        } else {
            "$fence$language\n$normalized\n$fence"
        }
    }

    /**
     * Escapes HTML special characters for safe interpolation inside inline HTML elements.
     */
    fun escapeHtml(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    /**
     * Allows only well-formed `http://` and `https://` URLs with a non-empty host.
     * Rejects `command:`, `vscode:`, `javascript:`, `data:`, `file:`, and malformed/whitespace-containing inputs.
     */
    fun isSafeExternalUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.isISOControl() }) {
            return false
        }
        val parsed = try {
            URI(trimmed)
        } catch (_: URISyntaxException) {
            return false
        }
        val scheme = parsed.scheme?.lowercase()
        val hasValidScheme = scheme == "https" || scheme == "http"
        val hasHost = !parsed.host.isNullOrBlank()
        return hasValidScheme && hasHost
    }

    /**
     * Converts Markdown (including VS Code `<span>` tags and fenced code blocks) to clean plain text.
     *
     * Lines inside fenced code blocks are preserved verbatim so generic types like `List<String>` are never mangled.
     */
    fun stripMarkdownForPlainText(markdown: String): String {
        val lines = normalizeLineEndings(markdown).lines()
        val output = mutableListOf<String>()
        val proseBuffer = mutableListOf<String>()
        var openFenceChar: Char? = null
        var openFenceLen = 0

        fun flushProse() {
            if (proseBuffer.isEmpty()) return
            val neutralized = MarkdownSanitizer.neutralizeLinksForPlainText(proseBuffer.joinToString("\n"))
            proseBuffer.clear()
            for (proseLine in neutralized.lines()) {
                stripProseLine(proseLine)?.let(output::add)
            }
        }

        for (line in lines) {
            val fenceMatch = FENCE_LINE_REGEX.matchEntire(line)
            if (openFenceChar != null) {
                val fenceRun = fenceMatch?.groupValues?.get(1)
                val trailingInfo = fenceMatch?.groupValues?.get(2)?.trim().orEmpty()
                val closesFence = fenceRun != null &&
                    fenceRun[0] == openFenceChar &&
                    fenceRun.length >= openFenceLen &&
                    trailingInfo.isEmpty()
                if (closesFence) {
                    openFenceChar = null
                    openFenceLen = 0
                } else {
                    output += line
                }
            } else if (fenceMatch != null) {
                flushProse()
                val fenceRun = fenceMatch.groupValues[1]
                openFenceChar = fenceRun[0]
                openFenceLen = fenceRun.length
            } else {
                proseBuffer += line
            }
        }
        flushProse()

        return MULTIPLE_BLANK_LINES_REGEX.replace(output.joinToString("\n"), "\n\n").trim()
    }

    internal fun normalizeLineEndings(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')

    internal fun inlineCode(text: String): String {
        val normalized = normalizeLineEndings(text).replace('\n', ' ')
        val ticks = "`".repeat(longestBacktickRun(normalized) + 1)
        val needsPadding = normalized.startsWith('`') ||
            normalized.endsWith('`') ||
            (normalized.startsWith(' ') && normalized.endsWith(' ') && normalized.isNotBlank())
        return if (needsPadding) "$ticks $normalized $ticks" else "$ticks$normalized$ticks"
    }

    internal fun sanitizeLabel(text: String): String = MarkdownSanitizer.sanitizePlainLabel(text)

    internal fun sanitizeBand1Markdown(text: String): String = MarkdownSanitizer.sanitizeBand1Markdown(text)

    internal fun sanitizeMarkdownProse(text: String): String = MarkdownSanitizer.sanitizeProse(text)

    internal fun capProse(text: String): String {
        val allLines = text.lines()
        val lineTruncated = allLines.size > MAX_DOC_PROSE_LINES
        val boundedLines = if (lineTruncated) allLines.take(MAX_DOC_PROSE_LINES) else allLines
        val joined = boundedLines.joinToString("\n").trimEnd()

        val charTruncated = joined.length > MAX_DOC_PROSE_CHARS
        if (!lineTruncated && !charTruncated) return joined

        val sliced = if (charTruncated) {
            val prefix = joined.take(MAX_DOC_PROSE_CHARS)
            val lastSpace = prefix.lastIndexOf(' ')
            if (lastSpace > MAX_DOC_PROSE_CHARS - WORD_BREAK_LOOKBACK) prefix.take(lastSpace) else prefix
        } else {
            joined
        }
        return "${sliced.trimEnd('.', ' ', '\n', '\\')}…"
    }

    private fun longestBacktickRun(text: String): Int {
        var longest = 0
        var current = 0
        for (ch in text) {
            if (ch == '`') {
                current++
                if (current > longest) longest = current
            } else {
                current = 0
            }
        }
        return longest
    }

    private fun stripProseLine(line: String): String? {
        if (HORIZONTAL_RULE_REGEX.matches(line)) return null
        var text = BR_TAG_REGEX.replace(line, " ")
        text = SPAN_TAG_REGEX.replace(text, "")
        text = HEADING_PREFIX_REGEX.replace(text, "")
        text = BLOCKQUOTE_PREFIX_REGEX.replace(text, "")
        text = MarkdownSanitizer.stripInlineCodeSpans(text)
        text = BOLD_ASTERISK_REGEX.replace(text) { it.groupValues[1] }
        text = BOLD_UNDERSCORE_REGEX.replace(text) { it.groupValues[1] }
        text = ITALIC_ASTERISK_REGEX.replace(text) { it.groupValues[1] }
        return text
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&amp;", "&")
    }
}
