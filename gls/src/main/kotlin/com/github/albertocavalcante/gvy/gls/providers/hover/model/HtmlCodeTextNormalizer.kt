// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import com.github.albertocavalcante.gvy.gls.documentation.InlineTagRenderer

private const val JAVADOC_CODE_PREFIX = "{@code"
private const val JAVADOC_LINK_PREFIX = "{@link"
private const val JAVADOC_LINKPLAIN_PREFIX = "{@linkplain"
private const val MAX_CODE_TAG_NESTING = 8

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
internal fun normalizeHtmlCodeText(raw: String, nestingDepth: Int = 0): String {
    if (nestingDepth >= MAX_CODE_TAG_NESTING) return raw
    if ('<' !in raw && '&' !in raw && "{@" !in raw) return raw
    val inlineTagEnds = computeInlineJavadocTagEnds(raw)
    val out = StringBuilder(raw.length)
    var pos = 0
    while (pos < raw.length) {
        pos = appendNextHtmlCodeToken(raw, pos, inlineTagEnds, nestingDepth, out)
    }
    return out.toString()
}

@Suppress("ReturnCount")
private fun appendNextHtmlCodeToken(
    raw: String,
    pos: Int,
    inlineTagEnds: Map<Int, Int>,
    nestingDepth: Int,
    out: StringBuilder,
): Int {
    val ch = raw[pos]
    if (ch == '{' && raw.getOrNull(pos + 1) == '@') {
        val tagEnd = inlineTagEnds[pos]
        if (tagEnd != null) {
            val rawTag = raw.substring(pos, tagEnd)
            val rendered = InlineTagRenderer.renderCodeInlineTag(rawTag)
            val normalized = if (isHtmlLinkInlineTag(rawTag)) {
                normalizeHtmlCodeText(rendered, nestingDepth + 1)
            } else {
                rendered
            }
            out.append(normalized)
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

private fun isHtmlLinkInlineTag(rawTag: String): Boolean =
    hasInlineTagPrefix(rawTag, JAVADOC_LINK_PREFIX) || hasInlineTagPrefix(rawTag, JAVADOC_LINKPLAIN_PREFIX)

private fun hasInlineTagPrefix(rawTag: String, prefix: String): Boolean {
    val after = if (rawTag.startsWith(prefix)) rawTag.getOrNull(prefix.length) else null
    return after != null && (after.isWhitespace() || after == '}')
}
