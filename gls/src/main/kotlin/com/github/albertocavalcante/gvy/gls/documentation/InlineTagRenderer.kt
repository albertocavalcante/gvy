// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.documentation

import com.github.albertocavalcante.groovyparser.ast.groovydoc.GroovydocInlineTag

/**
 * Renders GroovyDoc/JavaDoc inline tags to markdown.
 *
 * Supported tags:
 * - {@code ...} → `...`
 * - {@link ...} → formatted reference
 * - {@linkplain ...} → plain text reference
 * - {@literal ...} → escaped text
 * - {@value ...} → constant value (best effort)
 */
object InlineTagRenderer {
    /** Canonical inline token preserved in [Documentation] until inheritance resolution replaces or strips it. */
    const val INHERIT_DOC_TOKEN = "{@inheritDoc}"

    /**
     * Render pre-parsed inline tags from parser/core to markdown.
     * This is the preferred method as it avoids re-parsing.
     *
     * @param tags The list of parsed inline tags
     * @return Markdown-formatted text with tags rendered
     */
    fun renderTags(tags: List<GroovydocInlineTag>): String = tags.joinToString("") { renderTag(it) }

    /**
     * Render a single pre-parsed inline tag to markdown.
     *
     * @param tag The parsed inline tag
     * @return Markdown-formatted text
     */
    fun renderTag(tag: GroovydocInlineTag): String = when (tag.type) {
        GroovydocInlineTag.Type.CODE -> "`${tag.content}`"
        GroovydocInlineTag.Type.LINK -> "`${formatReference(tag.content)}`"
        GroovydocInlineTag.Type.LINKPLAIN -> formatReference(tag.content)
        GroovydocInlineTag.Type.LITERAL -> renderLiteral(tag.content)
        GroovydocInlineTag.Type.VALUE -> "`${tag.content.removePrefix("#")}`"
        GroovydocInlineTag.Type.INHERIT_DOC -> INHERIT_DOC_TOKEN
        GroovydocInlineTag.Type.DOC_ROOT -> "" // Document root path, not meaningful in hover
        GroovydocInlineTag.Type.UNKNOWN ->
            if (tag.content.isEmpty()) "{@${tag.tagName}}" else "{@${tag.tagName} ${tag.content}}"
    }

    /**
     * Render all inline tags in the given text to markdown, preserving Markdown fenced code blocks
     * and inline code spans verbatim and cleaning only whitespace adjacent to stripped `{@inheritDoc}` tags.
     *
     * @param text The text containing inline tags
     * @return Text with inline tags converted to markdown
     */
    fun render(text: String): String =
        if ("{@" !in text) text else transformOutsideCodeFences(text) { renderInlineProse(it, false) }

    /**
     * Render inline tags while preserving Markdown fenced code blocks, inline code spans, and
     * `{@inheritDoc}` tokens for later inheritance resolution.
     */
    internal fun renderPreservingInheritDoc(text: String): String =
        if ("{@" !in text) text else transformOutsideCodeFences(text) { renderInlineProse(it, true) }

    /**
     * Renders a single Javadoc inline tag `{@...}` into plain code text (without wrapping backticks or
     * HTML entity escaping) for content already inside an HTML `<pre>` or `<code>` region.
     */
    @Suppress("ReturnCount")
    internal fun renderCodeInlineTag(rawTag: String): String {
        if (!rawTag.startsWith("{@") || !rawTag.endsWith("}")) return rawTag
        val tagNameStart = 2
        val tagNameEnd = rawTag.indexOfAny(charArrayOf(' ', '\t', '\n', '\r', '}'), tagNameStart)
        if (tagNameEnd == -1) return rawTag
        val tagName = rawTag.substring(tagNameStart, tagNameEnd)
        val contentStart = when {
            rawTag[tagNameEnd] == '}' -> tagNameEnd
            rawTag[tagNameEnd] == '\r' && rawTag.getOrNull(tagNameEnd + 1) == '\n' -> tagNameEnd + 2
            else -> tagNameEnd + 1
        }
        val rawBody = rawTag.substring(contentStart, rawTag.length - 1)
        return when (tagName) {
            "code", "literal" -> trimCodeOrLiteralBlock(rawBody)
            "link", "linkplain" -> formatReference(rawBody.trim())
            "value" -> rawBody.trim().removePrefix("#")
            "inheritDoc", "docRoot" -> ""
            else -> rawTag
        }
    }

    private fun trimCodeOrLiteralBlock(rawBody: String): String {
        val bodyStart = findAfterLeadingBlankLine(rawBody)
        val bodyEnd = findBeforeTrailingBlankLine(rawBody, bodyStart)
        return rawBody.substring(bodyStart, bodyEnd)
    }

    private fun findAfterLeadingBlankLine(text: String): Int {
        var pos = 0
        while (pos < text.length && (text[pos] == ' ' || text[pos] == '\t')) pos++
        return when (text.getOrNull(pos)) {
            '\r' -> if (text.getOrNull(pos + 1) == '\n') pos + 2 else pos + 1
            '\n' -> pos + 1
            else -> 0
        }
    }

    private fun findBeforeTrailingBlankLine(text: String, bodyStart: Int): Int {
        var end = text.length
        while (end > bodyStart && (text[end - 1] == ' ' || text[end - 1] == '\t')) end--
        if (end <= bodyStart) return text.length
        return when (text[end - 1]) {
            '\n' -> if (end - 2 >= bodyStart && text[end - 2] == '\r') end - 2 else end - 1
            '\r' -> end - 1
            else -> text.length
        }
    }

    /**
     * Transforms prose segments outside Markdown fenced code blocks and block-bounded inline code spans.
     */
    internal fun transformOutsideMarkdownCode(text: String, transform: (String) -> String): String =
        transformOutsideCodeFences(text) { prose -> transformOutsideInlineCodeSpans(prose, transform) }

    /**
     * Returns true when [regex] matches any prose segment outside Markdown fenced code blocks and inline code spans.
     */
    internal fun containsOutsideMarkdownCode(text: String, regex: Regex): Boolean {
        var found = false
        transformOutsideCodeFences(text) { prose ->
            if (!found) {
                transformOutsideInlineCodeSpans(prose) { segment ->
                    if (!found && regex.containsMatchIn(segment)) found = true
                    segment
                }
            }
            prose
        }
        return found
    }
}

private val INLINE_FENCE_LINE_REGEX = Regex("""^[ ]{0,3}(`{3,}|~{3,})([^\n]*)$""")
private val BLANK_LINE_REGEX = Regex("""\n[ \t\r]*\n""")

private fun transformOutsideCodeFences(text: String, transformProse: (String) -> String): String {
    val out = mutableListOf<String>()
    val prose = mutableListOf<String>()
    var openFenceChar: Char? = null
    var openFenceLen = 0

    fun flushProse() {
        if (prose.isEmpty()) return
        out += transformProse(prose.joinToString("\n"))
        prose.clear()
    }

    for (line in text.lines()) {
        val (nextChar, nextLen, isFenceLine) = advanceInlineFence(line, openFenceChar, openFenceLen)
        if (isFenceLine) {
            if (openFenceChar == null) flushProse()
            out += line
        } else if (openFenceChar != null) {
            out += line
        } else {
            prose += line
        }
        openFenceChar = nextChar
        openFenceLen = nextLen
    }
    flushProse()
    return out.joinToString("\n")
}

private fun transformOutsideInlineCodeSpans(text: String, transform: (String) -> String): String {
    if ('`' !in text) return transform(text)
    val out = StringBuilder(text.length)
    var proseStart = 0
    var pos = 0
    while (pos < text.length) {
        if (text[pos] == '`') {
            val spanEnd = findInlineCodeSpanEnd(text, pos)
            if (proseStart < pos) out.append(transform(text.substring(proseStart, pos)))
            out.append(text, pos, spanEnd)
            pos = spanEnd
            proseStart = pos
        } else {
            pos++
        }
    }
    if (proseStart < text.length) out.append(transform(text.substring(proseStart)))
    return out.toString()
}

private fun advanceInlineFence(line: String, openChar: Char?, openLen: Int): Triple<Char?, Int, Boolean> {
    val fence = INLINE_FENCE_LINE_REGEX.matchEntire(line) ?: return Triple(openChar, openLen, false)
    val run = fence.groupValues[1]
    val info = fence.groupValues[2]
    return when {
        openChar != null && run[0] == openChar && run.length >= openLen && info.trim().isEmpty() ->
            Triple(null, 0, true)
        openChar == null && (run[0] != '`' || '`' !in info) ->
            Triple(run[0], run.length, true)
        else -> Triple(openChar, openLen, false)
    }
}

@Suppress("LoopWithTooManyJumpStatements")
private fun renderInlineProse(text: String, preserveInheritDoc: Boolean): String {
    val result = StringBuilder(text.length)
    var pos = 0
    while (pos < text.length) {
        if (text[pos] == '`') {
            val spanEnd = findInlineCodeSpanEnd(text, pos)
            result.append(text, pos, spanEnd)
            pos = spanEnd
            continue
        }
        val tagAdvance = tryAppendInlineTag(text, pos, preserveInheritDoc, result)
        if (tagAdvance != null) {
            pos = tagAdvance
            continue
        }
        result.append(text[pos])
        pos++
    }
    return result.toString()
}

private fun tryAppendInlineTag(text: String, pos: Int, preserveInheritDoc: Boolean, result: StringBuilder): Int? {
    if (text[pos] != '{' || text.getOrNull(pos + 1) != '@') return null
    val tagResult = processInlineTag(text, pos, preserveInheritDoc) ?: return null
    if (tagResult.removedInheritDoc) {
        return skipRemovedTagGap(result, text, tagResult.nextPosition)
    }
    result.append(tagResult.rendered)
    return tagResult.nextPosition
}

private fun findInlineCodeSpanEnd(text: String, start: Int): Int {
    var ticks = 0
    while (start + ticks < text.length && text[start + ticks] == '`') ticks++
    var backslashes = 0
    var idx = start - 1
    while (idx >= 0 && text[idx] == '\\') {
        backslashes++
        idx--
    }
    if (backslashes % 2 == 1) return start + ticks

    val limit = BLANK_LINE_REGEX.find(text, start + ticks)?.range?.first ?: text.length
    var pos = start + ticks
    while (pos < limit) {
        if (text[pos] == '`') {
            var run = 0
            while (pos + run < limit && text[pos + run] == '`') run++
            if (run == ticks) return pos + run
            pos += run
        } else {
            pos++
        }
    }
    return start + ticks
}

private fun skipRemovedTagGap(out: StringBuilder, text: String, nextPos: Int): Int {
    val prevChar = if (out.isNotEmpty()) out[out.length - 1] else null
    val afterChar = text.getOrNull(nextPos)
    val shouldTrimLeft = (prevChar == ' ' || prevChar == '\t') &&
        (afterChar == null || afterChar in " \t\n.,;:!?")
    if (shouldTrimLeft) {
        while (out.isNotEmpty() && (out[out.length - 1] == ' ' || out[out.length - 1] == '\t')) {
            out.deleteCharAt(out.length - 1)
        }
    }
    var after = nextPos
    val atLineStart = prevChar == null || prevChar == '\n'
    if (atLineStart) {
        while (after < text.length && (text[after] == ' ' || text[after] == '\t')) after++
    }
    return after
}

/**
 * Result of processing an inline tag.
 */
private data class TagProcessingResult(
    val rendered: String,
    val nextPosition: Int,
    val removedInheritDoc: Boolean = false,
)

/**
 * Process a single inline tag starting at the given position.
 */
private fun processInlineTag(text: String, tagStart: Int, preserveInheritDoc: Boolean): TagProcessingResult? {
    val tagNameStart = tagStart + 2
    val tagNameEnd = text.indexOfAny(charArrayOf(' ', '\t', '\n', '}'), tagNameStart)
    if (tagNameEnd == -1) {
        return null
    }

    val tagName = text.substring(tagNameStart, tagNameEnd)
    val contentStart = if (text[tagNameEnd] == '}') tagNameEnd else tagNameEnd + 1
    val closingBrace = findClosingBrace(text, contentStart)
    if (closingBrace == -1) {
        return null
    }

    val content = text.substring(contentStart, closingBrace).trim()
    val isInheritDoc = tagName == "inheritDoc"
    val rendered = if (isInheritDoc && preserveInheritDoc) {
        InlineTagRenderer.INHERIT_DOC_TOKEN
    } else {
        renderByTagName(tagName, content)
    }

    return TagProcessingResult(
        rendered = rendered,
        nextPosition = closingBrace + 1,
        removedInheritDoc = isInheritDoc && !preserveInheritDoc,
    )
}

/**
 * Render content based on tag name.
 *
 * This helper extracts the tag type branching logic.
 */
private fun renderByTagName(tagName: String, content: String): String = when (tagName) {
    "code" -> "`$content`"
    "link" -> "`${formatReference(content)}`"
    "linkplain" -> formatReference(content)
    "literal" -> renderLiteral(content)
    "value" -> "`${content.removePrefix("#")}`"
    "inheritDoc", "docRoot" -> ""
    else -> if (content.isEmpty()) "{@$tagName}" else "{@$tagName $content}" // Unknown tag, keep as-is
}

/**
 * Find the closing brace for an inline tag, handling nested braces.
 */
private fun findClosingBrace(text: String, startPos: Int): Int {
    var braceCount = 1
    var pos = startPos

    while (pos < text.length && braceCount > 0) {
        when (text[pos]) {
            '{' -> braceCount++
            '}' -> {
                braceCount--
                if (braceCount == 0) return pos
            }
        }
        pos++
    }

    return -1 // No matching closing brace found
}

/**
 * Render {@literal ...} tag with HTML entity escaping.
 *
 * Escapes special characters that might be interpreted as markdown.
 */
private fun renderLiteral(content: String): String = buildString(content.length) {
    content.forEach { char ->
        when (char) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(char)
        }
    }
}

/**
 * Format a reference (class, method, field) for display, preserving any explicit label.
 *
 * Examples:
 * - "java.util.List" → "List"
 * - "String#length()" → "String.length()"
 * - "#method()" → "method()"
 * - "com.example.MyClass#CONSTANT" → "MyClass.CONSTANT"
 * - "Release the owner of v1.2 files." → "the owner of v1.2 files."
 * - "Foo#bar(String, int) custom label" → "custom label"
 */
private fun formatReference(content: String): String {
    val (reference, label) = splitReferenceAndLabel(content)
    if (label != null) {
        return label
    }

    // Handle #method or #field (local reference)
    if (reference.startsWith("#")) {
        return reference.removePrefix("#")
    }

    // Handle Class#member
    val parts = reference.split("#", limit = 2)
    val className = parts[0].trim()
    val memberName = parts.getOrNull(1)?.trim()

    // Extract simple class name (last part after '.')
    val simpleClassName = className.substringAfterLast('.')

    return if (memberName != null) {
        // Format as ClassName.member
        "$simpleClassName.$memberName"
    } else {
        // Just the class name
        simpleClassName
    }
}

private fun splitReferenceAndLabel(content: String): Pair<String, String?> {
    val trimmed = content.trim()
    var parenDepth = 0
    for (index in trimmed.indices) {
        when (trimmed[index]) {
            '(' -> parenDepth++
            ')' -> if (parenDepth > 0) parenDepth--
            else -> if (parenDepth == 0 && trimmed[index].isWhitespace()) {
                val reference = trimmed.substring(0, index)
                val label = trimmed.substring(index).trim().takeIf { it.isNotEmpty() }
                return reference to label
            }
        }
    }
    return trimmed to null
}
