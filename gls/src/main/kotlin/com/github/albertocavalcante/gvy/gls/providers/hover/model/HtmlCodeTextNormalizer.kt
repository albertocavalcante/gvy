// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import com.github.albertocavalcante.gvy.gls.documentation.InlineTagRenderer

private const val JAVADOC_CODE_PREFIX = "{@code"

/**
 * Unwraps a whole-block `{@code ...}` wrapper inside an HTML `<pre>` element only when its
 * balanced closing brace is the final non-whitespace character of [rawInner].
 */
@Suppress("ReturnCount")
internal fun unwrapWholeJavadocCodeBlock(rawInner: String): String? {
    val trimmed = rawInner.trim()
    if (!trimmed.startsWith(JAVADOC_CODE_PREFIX)) return null
    val afterName = JAVADOC_CODE_PREFIX.length
    val delimiter = trimmed.getOrNull(afterName) ?: return null
    if (!delimiter.isWhitespace() && delimiter != '}') return null
    val tagEnd = findInlineJavadocTagEnd(trimmed, 0) ?: return null
    if (tagEnd != trimmed.length) return null
    return trimmed.substring(afterName, tagEnd - 1).trimStart(' ', '\t')
}

/**
 * Normalizes HTML `<pre>` / `<code>` inner text into plain code text by rendering embedded Javadoc
 * inline tags (`{@code}`, `{@literal}`, `{@link}`, `{@linkplain}`, `{@value}`), stripping known HTML
 * tags, and decoding HTML entities in a single pass while keeping `{@code}` / `{@literal}` verbatim.
 */
internal fun normalizeHtmlCodeText(raw: String): String {
    if ('<' !in raw && '&' !in raw && "{@" !in raw) return raw
    val inlineTagEnds = computeInlineJavadocTagEnds(raw)
    val out = StringBuilder(raw.length)
    var pos = 0
    while (pos < raw.length) {
        pos = appendNextHtmlCodeToken(raw, pos, inlineTagEnds, out)
    }
    return out.toString()
}

@Suppress("ReturnCount")
private fun appendNextHtmlCodeToken(raw: String, pos: Int, inlineTagEnds: Map<Int, Int>, out: StringBuilder): Int {
    val ch = raw[pos]
    if (ch == '{' && raw.getOrNull(pos + 1) == '@') {
        val tagEnd = inlineTagEnds[pos]
        if (tagEnd != null) {
            out.append(InlineTagRenderer.renderCodeInlineTag(raw.substring(pos, tagEnd)))
            return tagEnd
        }
    }
    if (ch == '<') {
        val tag = parseHtmlTagAt(raw, pos)
        if (tag != null) {
            return if (tag.name in DANGEROUS_HTML_TAGS && !tag.isClosing && !tag.isSelfClosing) {
                findRawBlockCloseEnd(raw, tag.endExclusive, tag.name)
            } else {
                tag.endExclusive
            }
        }
    }
    if (ch == '&') {
        val entity = decodeEntityAt(raw, pos)
        if (entity != null) {
            out.append(entity.text)
            return entity.endExclusive
        }
    }
    out.append(ch)
    return pos + 1
}
