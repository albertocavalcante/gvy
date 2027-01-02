// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

private const val HTML_COMMENT_OPEN_LEN = 4
private const val HTML_COMMENT_CLOSE_LEN = 3
private const val MAX_HTML_NESTING_DEPTH = 32

private val COLLAPSE_SPACES_REGEX = Regex("""[ \t]+""")
private val MULTI_BLANK_LINES_REGEX = Regex("""\n{3,}""")
private val HTML_CODE_WRAPPER_REGEX = Regex(
    """^\s*<code\b[^>]*>(.*)</code\s*>\s*$""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
)

/**
 * Compiler-free deterministic HTML-to-Markdown normalizer for Javadoc, Groovydoc, and Jenkins shared-library HTML.
 *
 * Preserves existing Markdown fenced code blocks, inline code spans, Javadoc `{@...}` inline tags, and
 * Groovy generic type arguments (`List<String>`, `List<Object>`, `Map<K, V>`, `Pair<A, B>`). Strips
 * active/dangerous blocks (`<script>`, `<style>`, `<iframe>`, `<object>`, `<embed>`) and rejects unsafe
 * URL schemes on `<a>` tags.
 */
object HtmlToMarkdownNormalizer {

    /**
     * Converts HTML markup in [input] into clean, safe CommonMark.
     */
    fun normalize(input: String): String {
        val normalized = CodeFence.normalizeLineEndings(input)
        if ('<' !in normalized && '&' !in normalized) {
            val withoutLeadingBlankLines = normalized.trimStart('\n')
            return if (isIndentedCodeLine(withoutLeadingBlankLines.substringBefore('\n'))) {
                withoutLeadingBlankLines.trimEnd()
            } else {
                normalized.trim()
            }
        }
        return normalizePreservingCodeFences(normalized)
    }

    private fun normalizePreservingCodeFences(text: String): String {
        val segments = mutableListOf<Pair<Boolean, String>>()
        val buffer = mutableListOf<String>()
        var openFenceChar: Char? = null
        var openFenceLen = 0
        var htmlPreDepth = 0
        var inHtmlComment = false

        fun flush(isFence: Boolean) {
            if (buffer.isEmpty()) return
            segments += isFence to buffer.joinToString("\n")
            buffer.clear()
        }

        for (line in text.lines()) {
            val match = matchFenceLine(line)
            if (openFenceChar != null) {
                buffer += line
                if (closesFenceLine(match, openFenceChar, openFenceLen)) {
                    flush(isFence = true)
                    openFenceChar = null
                    openFenceLen = 0
                }
            } else if (!inHtmlComment && htmlPreDepth == 0 && opensFenceLine(match)) {
                flush(isFence = false)
                val fenceRun = requireNotNull(match).groupValues[1]
                openFenceChar = fenceRun[0]
                openFenceLen = fenceRun.length
                buffer += line
            } else {
                val (nextComment, outsideComments) = advanceHtmlCommentState(inHtmlComment, line)
                inHtmlComment = nextComment
                htmlPreDepth = updateHtmlPreDepth(htmlPreDepth, outsideComments)
                buffer += line
            }
        }
        flush(isFence = openFenceChar != null)

        val rebuilt = segments.joinToString("\n") { (isFence, chunk) ->
            if (isFence) chunk else cleanupProseSpacing(HtmlBlockConverter().convert(chunk))
        }
        return collapseBlankLinesOutsideFences(rebuilt).trimStart('\n').trimEnd()
    }

    private fun advanceHtmlCommentState(startsInComment: Boolean, line: String): Pair<Boolean, String> {
        var inComment = startsInComment
        val outside = StringBuilder(line.length)
        var pos = 0
        while (pos < line.length) {
            when {
                inComment -> {
                    val close = line.indexOf("-->", pos)
                    if (close < 0) return true to outside.toString()
                    inComment = false
                    pos = close + HTML_COMMENT_CLOSE_LEN
                }
                line[pos] == '`' -> {
                    val span = matchInlineCodeSpan(line, pos)
                    pos = span?.endExclusive ?: (pos + countRun(line, pos, '`'))
                }
                line.startsWith("<!--", pos) && !isEscaped(line, pos) -> {
                    inComment = true
                    pos += HTML_COMMENT_OPEN_LEN
                }
                else -> {
                    outside.append(line[pos])
                    pos++
                }
            }
        }
        return inComment to outside.toString()
    }

    private fun updateHtmlPreDepth(currentDepth: Int, lineOutsideComments: String): Int {
        var depth = currentDepth
        var pos = 0
        while (pos < lineOutsideComments.length) {
            val tag = if (lineOutsideComments[pos] == '<' && !isEscaped(lineOutsideComments, pos)) {
                parseHtmlTagAt(lineOutsideComments, pos)?.takeIf { it.name == "pre" }
            } else {
                null
            }
            if (tag != null) {
                depth = if (tag.isClosing) (depth - 1).coerceAtLeast(0) else depth + 1
                pos = tag.endExclusive
            } else {
                pos++
            }
        }
        return depth
    }
}

private data class ListFrame(val ordered: Boolean, var itemCount: Int = 0)

private class HtmlBlockConverter(
    private val listStack: ArrayDeque<ListFrame> = ArrayDeque(),
    private val nestingDepth: Int = 0,
    private val insideListItem: Boolean = false,
) {
    private val unclosedTags = hashSetOf<String>()

    fun convert(text: String): String {
        val inlineTagEnds = computeInlineJavadocTagEnds(text)
        val out = StringBuilder(text.length)
        var pos = 0
        while (pos < text.length) {
            pos = processNextToken(text, pos, inlineTagEnds, out)
        }
        return out.toString()
    }

    private fun findCloseCached(text: String, contentStart: Int, tagName: String): Pair<Int, Int>? {
        if (nestingDepth >= MAX_HTML_NESTING_DEPTH || tagName in unclosedTags) return null
        val found = findMatchingCloseTag(text, contentStart, tagName)
        if (found == null) unclosedTags += tagName
        return found
    }

    @Suppress("ReturnCount")
    private fun processNextToken(text: String, pos: Int, inlineTagEnds: Map<Int, Int>, out: StringBuilder): Int {
        val ch = text[pos]
        if (ch == '`') {
            val span = matchInlineCodeSpan(text, pos)
            val end = span?.endExclusive ?: (pos + countRun(text, pos, '`'))
            out.append(text, pos, end)
            return end
        }
        if (ch == '{' && pos + 1 < text.length && text[pos + 1] == '@') {
            val end = inlineTagEnds[pos]
            if (end != null) {
                out.append(text, pos, end)
                return end
            }
        }
        if (ch == '&') {
            val entity = decodeEntityAt(text, pos)
            if (entity != null) {
                out.append(entity.text)
                return entity.endExclusive
            }
        }
        if (ch == '<') {
            return processAngleBracket(text, pos, out)
        }
        out.append(ch)
        return pos + 1
    }

    @Suppress("ReturnCount")
    private fun processAngleBracket(text: String, pos: Int, out: StringBuilder): Int {
        if (isEscaped(text, pos)) {
            out.append('<')
            return pos + 1
        }
        if (text.startsWith("<!--", pos)) {
            val close = text.indexOf("-->", pos + HTML_COMMENT_OPEN_LEN)
            return if (close >= 0) close + HTML_COMMENT_CLOSE_LEN else text.length
        }
        val tag = parseHtmlTagAt(text, pos)
        if (tag == null) {
            out.append('<')
            return pos + 1
        }
        return handleTag(text, tag, out)
    }

    @Suppress("CyclomaticComplexMethod")
    private fun handleTag(text: String, tag: ParsedHtmlTag, out: StringBuilder): Int = when {
        tag.name in DANGEROUS_HTML_TAGS -> skipDangerousHtmlBlock(text, tag)
        tag.name == "br" -> appendHardBreakAndAdvance(text, tag.endExclusive, out)
        tag.name == "hr" || tag.name == "p" -> {
            appendParagraphBreak(out)
            tag.endExclusive
        }
        tag.name == "pre" && !tag.isClosing -> handlePreTag(text, tag, out)
        tag.name in HEADING_HTML_TAGS && !tag.isClosing -> handleHeadingTag(text, tag, out)
        tag.name == "blockquote" && !tag.isClosing -> handleBlockquoteTag(text, tag, out)
        tag.name in INLINE_CODE_HTML_TAGS && !tag.isClosing -> handleInlineCodeTag(text, tag, out)
        tag.name in BOLD_HTML_TAGS && !tag.isClosing -> handleEmphasisTag(text, tag, "**", out)
        tag.name in ITALIC_HTML_TAGS && !tag.isClosing -> handleEmphasisTag(text, tag, "*", out)
        tag.name == "a" && !tag.isClosing -> handleAnchorTag(text, tag, out)
        tag.name == "ul" || tag.name == "ol" -> handleListContainer(tag, out)
        tag.name == "li" && !tag.isClosing -> handleListItem(text, tag, out)
        tag.name == "dt" && !tag.isClosing -> handleDefinitionTerm(text, tag, out)
        tag.name == "dd" && !tag.isClosing -> handleDefinitionDesc(text, tag, out)
        tag.name == "tr" && !tag.isClosing -> handleTableRow(text, tag, out)
        tag.name in BLOCK_CONTAINER_HTML_TAGS -> {
            appendLineBreak(out)
            tag.endExclusive
        }
        else -> tag.endExclusive
    }

    private fun handlePreTag(text: String, tag: ParsedHtmlTag, out: StringBuilder): Int {
        val (innerEnd, afterClose) = findCloseCached(text, tag.endExclusive, "pre")
            ?: return tag.endExclusive
        val codeContent = extractPreCodeContent(text.substring(tag.endExclusive, innerEnd))
        if (codeContent.isNotEmpty()) {
            appendParagraphBreak(out)
            out.append(CodeFence.wrap(codeContent, ""))
            appendParagraphBreak(out)
        }
        return afterClose
    }

    private fun handleHeadingTag(text: String, tag: ParsedHtmlTag, out: StringBuilder): Int {
        val (innerEnd, afterClose) = findCloseCached(text, tag.endExclusive, tag.name)
            ?: return tag.endExclusive
        val heading = convertInlineCollapsed(text.substring(tag.endExclusive, innerEnd))
        if (heading.isNotEmpty()) {
            appendParagraphBreak(out)
            out.append("**").append(heading).append("**")
            appendParagraphBreak(out)
        }
        return afterClose
    }

    private fun handleBlockquoteTag(text: String, tag: ParsedHtmlTag, out: StringBuilder): Int {
        val (innerEnd, afterClose) = findCloseCached(text, tag.endExclusive, "blockquote")
            ?: return tag.endExclusive
        val child = HtmlBlockConverter(nestingDepth = nestingDepth + 1)
        val inner = cleanupProseSpacing(child.convert(text.substring(tag.endExclusive, innerEnd)))
        if (inner.isNotEmpty()) {
            appendParagraphBreak(out)
            val quoted = inner.lines().joinToString("\n") { line ->
                if (line.isBlank()) ">" else "> $line"
            }
            out.append(quoted)
            appendParagraphBreak(out)
        }
        return afterClose
    }

    private fun handleInlineCodeTag(text: String, tag: ParsedHtmlTag, out: StringBuilder): Int {
        val (innerEnd, afterClose) = findCloseCached(text, tag.endExclusive, tag.name)
            ?: return tag.endExclusive
        val raw = text.substring(tag.endExclusive, innerEnd)
        val decoded = normalizeHtmlCodeText(raw).trim('\n')
        if (decoded.isNotEmpty()) {
            out.append(CodeFence.inlineCode(decoded))
        }
        return afterClose
    }

    private fun handleEmphasisTag(text: String, tag: ParsedHtmlTag, marker: String, out: StringBuilder): Int {
        val (innerEnd, afterClose) = findCloseCached(text, tag.endExclusive, tag.name)
            ?: return tag.endExclusive
        val child = HtmlBlockConverter(listStack, nestingDepth + 1)
        val converted = child.convert(text.substring(tag.endExclusive, innerEnd))
        val trimmed = converted.trim()
        if (trimmed.isNotEmpty()) {
            if (converted.first().isWhitespace()) out.append(' ')
            out.append(marker).append(trimmed).append(marker)
            if (converted.last().isWhitespace()) out.append(' ')
        }
        return afterClose
    }

    private fun handleAnchorTag(text: String, tag: ParsedHtmlTag, out: StringBuilder): Int {
        val (innerEnd, afterClose) = findCloseCached(text, tag.endExclusive, "a")
            ?: return tag.endExclusive
        val label = convertInlineCollapsed(text.substring(tag.endExclusive, innerEnd))
        val href = extractHrefAttribute(tag.attributes)
        if (label.isNotEmpty()) {
            if (href != null && CodeFence.isSafeExternalUrl(href)) {
                val safeLabel = label.replace("[", "\\[").replace("]", "\\]")
                val safeUrl = href.replace("(", "%28").replace(")", "%29")
                out.append("[").append(safeLabel).append("](").append(safeUrl).append(")")
            } else {
                out.append(label)
            }
        }
        return afterClose
    }

    private fun handleListContainer(tag: ParsedHtmlTag, out: StringBuilder): Int {
        if (tag.isClosing) {
            if (listStack.isNotEmpty()) listStack.removeLast()
            if (listStack.isEmpty() && !insideListItem) appendParagraphBreak(out) else appendLineBreak(out)
        } else {
            if (listStack.isEmpty() && !insideListItem) appendParagraphBreak(out) else appendLineBreak(out)
            listStack.addLast(ListFrame(ordered = tag.name == "ol"))
        }
        return tag.endExclusive
    }

    private fun handleListItem(text: String, tag: ParsedHtmlTag, out: StringBuilder): Int {
        if (nestingDepth >= MAX_HTML_NESTING_DEPTH) return tag.endExclusive
        val (innerEnd, afterClose) = findListItemEnd(text, tag.endExclusive)
        val frame = listStack.lastOrNull()
        val marker = if (frame != null && frame.ordered) {
            frame.itemCount++
            "${frame.itemCount}. "
        } else {
            "- "
        }
        // Start nested lists inside this <li> at depth 0; outer continuation indentation matches marker width.
        val child = HtmlBlockConverter(nestingDepth = nestingDepth + 1, insideListItem = true)
        val itemContent = cleanupProseSpacing(child.convert(text.substring(tag.endExclusive, innerEnd)))
        if (itemContent.isNotEmpty()) {
            appendLineBreak(out)
            val lines = itemContent.lines()
            val indent = " ".repeat(marker.length)
            out.append(marker).append(lines.first())
            for (continuation in lines.drop(1)) {
                out.append('\n')
                if (continuation.isNotBlank()) {
                    out.append(indent).append(continuation)
                }
            }
            appendLineBreak(out)
        }
        return afterClose
    }

    private fun handleDefinitionTerm(text: String, tag: ParsedHtmlTag, out: StringBuilder): Int {
        val (innerEnd, afterClose) = findCloseCached(text, tag.endExclusive, "dt")
            ?: return tag.endExclusive
        val term = convertInlineCollapsed(text.substring(tag.endExclusive, innerEnd))
        if (term.isNotEmpty()) {
            appendParagraphBreak(out)
            out.append("**").append(term).append("**")
            appendLineBreak(out)
        }
        return afterClose
    }

    private fun handleDefinitionDesc(text: String, tag: ParsedHtmlTag, out: StringBuilder): Int {
        val (innerEnd, afterClose) = findCloseCached(text, tag.endExclusive, "dd")
            ?: return tag.endExclusive
        val desc = convertInlineCollapsed(text.substring(tag.endExclusive, innerEnd))
        if (desc.isNotEmpty()) {
            appendLineBreak(out)
            out.append("- ").append(desc)
            appendLineBreak(out)
        }
        return afterClose
    }

    private fun handleTableRow(text: String, tag: ParsedHtmlTag, out: StringBuilder): Int {
        val (innerEnd, afterClose) = findCloseCached(text, tag.endExclusive, "tr")
            ?: return tag.endExclusive
        val cells = extractTableRowCells(text.substring(tag.endExclusive, innerEnd)) { convertInlineCollapsed(it) }
        val row = cells.filter { it.isNotEmpty() }.joinToString(" — ")
        if (row.isNotEmpty()) {
            appendLineBreak(out)
            out.append(row)
            return appendHardBreakAndAdvance(text, afterClose, out)
        }
        return afterClose
    }

    private fun convertInlineCollapsed(inner: String): String {
        val child = HtmlBlockConverter(nestingDepth = nestingDepth + 1)
        val converted = child.convert(inner).replace('\n', ' ')
        return COLLAPSE_SPACES_REGEX.replace(converted, " ").trim()
    }
}

private fun skipDangerousHtmlBlock(text: String, tag: ParsedHtmlTag): Int = if (tag.isClosing || tag.isSelfClosing) {
    tag.endExclusive
} else {
    findRawBlockCloseEnd(text, tag.endExclusive, tag.name)
}

private fun extractTableRowCells(rowInner: String, renderCell: (String) -> String): List<String> {
    val cells = mutableListOf<String>()
    var pos = 0
    while (pos < rowInner.length) {
        val lt = rowInner.indexOf('<', pos)
        if (lt < 0) break
        val cellTag = parseHtmlTagAt(rowInner, lt)?.takeIf(::isOpeningTableCell)
        val close = cellTag?.let { findMatchingCloseTag(rowInner, it.endExclusive, it.name) }
        if (cellTag != null && close != null) {
            cells += renderCell(rowInner.substring(cellTag.endExclusive, close.first))
            pos = close.second
        } else {
            pos = lt + 1
        }
    }
    return cells
}

private fun isOpeningTableCell(tag: ParsedHtmlTag): Boolean = !tag.isClosing && (tag.name == "td" || tag.name == "th")

private fun extractPreCodeContent(rawInner: String): String {
    val codeTagMatch = HTML_CODE_WRAPPER_REGEX.matchEntire(rawInner)
    val unwrapped = codeTagMatch?.groupValues?.get(1) ?: rawInner
    val javadocCode = unwrapWholeJavadocCodeBlock(unwrapped)
    val trimmed = unwrapped.trim()
    val isSingleBacktickWrap = trimmed.startsWith('`') && !trimmed.startsWith("```")
    val inlineSpan = if (javadocCode == null && codeTagMatch == null && isSingleBacktickWrap) {
        matchInlineCodeSpan(trimmed, 0)?.takeIf { it.endExclusive == trimmed.length }
    } else {
        null
    }
    val rawCode = when {
        javadocCode != null -> javadocCode
        inlineSpan != null -> trimmed.substring(inlineSpan.contentStart, inlineSpan.contentEnd)
        else -> normalizeHtmlCodeText(unwrapped)
    }
    return trimOuterBlankNewlines(rawCode)
}

private fun trimOuterBlankNewlines(text: String): String {
    var start = 0
    while (start < text.length && text[start] == '\n') start++
    return text.substring(start).trimEnd('\n', ' ', '\t')
}

@Suppress("LoopWithTooManyJumpStatements")
private fun findListItemEnd(text: String, contentStart: Int): Pair<Int, Int> {
    var nestedListDepth = 0
    var pos = contentStart
    while (pos < text.length) {
        val nextLt = text.indexOf('<', pos)
        if (nextLt < 0) return text.length to text.length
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
        if (tag == null) {
            pos = nextLt + 1
            continue
        }
        val boundary = checkListItemBoundary(tag, nextLt, nestedListDepth)
        if (boundary != null) return boundary
        nestedListDepth = updateNestedListDepth(tag, nestedListDepth)
        pos = tag.endExclusive
    }
    return text.length to text.length
}

private fun checkListItemBoundary(tag: ParsedHtmlTag, tagStart: Int, nestedListDepth: Int): Pair<Int, Int>? {
    if (nestedListDepth != 0) return null
    return when {
        tag.name == "li" && tag.isClosing -> tagStart to tag.endExclusive
        tag.name == "li" && !tag.isClosing -> tagStart to tagStart
        (tag.name == "ul" || tag.name == "ol") && tag.isClosing -> tagStart to tagStart
        else -> null
    }
}

private fun updateNestedListDepth(tag: ParsedHtmlTag, currentDepth: Int): Int = when {
    tag.name != "ul" && tag.name != "ol" -> currentDepth
    tag.isClosing -> (currentDepth - 1).coerceAtLeast(0)
    else -> currentDepth + 1
}

private fun appendHardBreakAndAdvance(text: String, afterTag: Int, out: StringBuilder): Int {
    var pos = afterTag
    while (pos < text.length && (text[pos] == ' ' || text[pos] == '\t')) pos++
    val nextPos = if (pos < text.length && text[pos] == '\n') pos + 1 else afterTag
    val followedByBlankLine = nextPos < text.length && text[nextPos] == '\n'
    when {
        out.isEmpty() -> Unit
        followedByBlankLine || out.endsWith('\n') -> appendParagraphBreak(out)
        else -> {
            trimTrailingHorizontalSpaces(out, onlyIfBlankLine = false)
            if (out.isNotEmpty() && !out.endsWith('\n')) out.append("  \n")
        }
    }
    return nextPos
}

private fun appendLineBreak(out: StringBuilder) {
    if (out.isEmpty()) return
    trimTrailingHorizontalSpaces(out, onlyIfBlankLine = true)
    if (out.isEmpty() || out.endsWith('\n')) return
    out.append('\n')
}

private fun appendParagraphBreak(out: StringBuilder) {
    if (out.isEmpty()) return
    when {
        out.endsWith("\n\n") -> Unit
        out.endsWith('\n') -> {
            out.setLength(out.length - 1)
            trimTrailingHorizontalSpaces(out, onlyIfBlankLine = false)
            out.append("\n\n")
        }
        else -> {
            trimTrailingHorizontalSpaces(out, onlyIfBlankLine = false)
            if (out.isNotEmpty()) out.append("\n\n")
        }
    }
}

private fun trimTrailingHorizontalSpaces(out: StringBuilder, onlyIfBlankLine: Boolean) {
    var pos = out.length
    while (pos > 0 && (out[pos - 1] == ' ' || out[pos - 1] == '\t')) {
        pos--
    }
    if (!onlyIfBlankLine || pos == 0 || out[pos - 1] == '\n') {
        out.setLength(pos)
    }
}

private fun cleanupProseSpacing(text: String): String {
    val result = mutableListOf<String>()
    var openFenceChar: Char? = null
    var openFenceLen = 0
    var inList = false
    var canStartIndentedCode = true
    for (line in text.lines()) {
        val match = matchFenceLine(line)
        if (openFenceChar != null) {
            result += line
            if (closesFenceLine(match, openFenceChar, openFenceLen)) {
                openFenceChar = null
                openFenceLen = 0
            }
        } else if (opensFenceLine(match)) {
            val fenceRun = requireNotNull(match).groupValues[1]
            openFenceChar = fenceRun[0]
            openFenceLen = fenceRun.length
            result += line
            inList = false
            canStartIndentedCode = false
        } else if (canStartIndentedCode && !inList && isIndentedCodeLine(line)) {
            result += line.trimEnd()
            canStartIndentedCode = true
        } else {
            val cleaned = cleanupProseLine(line, inList)
            inList = isListOrContinuationLine(cleaned, inList)
            canStartIndentedCode = cleaned.isEmpty()
            result += cleaned
        }
    }
    return collapseBlankLinesOutsideFences(result.joinToString("\n")).trimStart('\n').trimEnd()
}

private fun isIndentedCodeLine(line: String): Boolean =
    line.isNotBlank() && (line.startsWith("    ") || line.startsWith("\t"))

private fun cleanupProseLine(line: String, inList: Boolean): String {
    val trimmedRight = line.trimEnd()
    if (trimmedRight.isEmpty()) return ""
    val hardBreakSuffix = if (line.endsWith("  ")) "  " else ""
    val strippedLeft = trimmedRight.trimStart()
    val isListOrQuote = isListStart(strippedLeft) || strippedLeft.startsWith(">")
    val keepIndent = isListOrQuote || (inList && trimmedRight.startsWith("  "))
    val body = if (keepIndent) trimmedRight else strippedLeft
    return body + hardBreakSuffix
}

private fun isListStart(trimmedLeft: String): Boolean = trimmedLeft.startsWith("- ") ||
    (trimmedLeft.firstOrNull()?.isDigit() == true && trimmedLeft.contains(". "))

private fun isListOrContinuationLine(cleaned: String, wasInList: Boolean): Boolean {
    if (cleaned.isEmpty()) return false
    val trimmedLeft = cleaned.trimStart()
    return isListStart(trimmedLeft) || (wasInList && cleaned.startsWith("  "))
}

private fun collapseBlankLinesOutsideFences(text: String): String {
    val out = StringBuilder(text.length)
    val proseBuf = StringBuilder()
    var openFenceChar: Char? = null
    var openFenceLen = 0

    fun flushProse() {
        if (proseBuf.isEmpty()) return
        out.append(MULTI_BLANK_LINES_REGEX.replace(proseBuf.toString(), "\n\n"))
        proseBuf.clear()
    }

    val lines = text.lines()
    lines.forEachIndexed { index, line ->
        val suffix = if (index < lines.lastIndex) "\n" else ""
        val match = matchFenceLine(line)
        if (openFenceChar != null) {
            out.append(line).append(suffix)
            if (closesFenceLine(match, openFenceChar, openFenceLen)) {
                openFenceChar = null
                openFenceLen = 0
            }
        } else if (opensFenceLine(match)) {
            flushProse()
            val fenceRun = requireNotNull(match).groupValues[1]
            openFenceChar = fenceRun[0]
            openFenceLen = fenceRun.length
            out.append(line).append(suffix)
        } else {
            proseBuf.append(line).append(suffix)
        }
    }
    flushProse()
    return out.toString()
}
