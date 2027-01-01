// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.documentation

private const val TRIPLE_SLASH = "///"
private const val QUADRUPLE_SLASH = "////"
private const val COMMENT_OPEN_LEN = 4
private const val COMMENT_CLOSE_LEN = 3

private val BLOCK_TAG_LINE_REGEX = Regex(
    """^\s*@(param|return|throws|exception|deprecated|since|author|see)(?:\s+(.*))?$""",
)
private val FENCE_LINE_REGEX = Regex("""^[ ]{0,3}(`{3,}|~{3,})([^\n]*)$""")
private val LEADING_TOKEN_REGEX = Regex("""^(\S+)(?:\s+(.*))?$""")

/**
 * Compiler-free parser for Groovy 6 `///` triple-slash Markdown documentation comments.
 *
 * Strips `///` plus at most one optional leading space per line so nested Markdown lists and fenced
 * code blocks preserve their exact indentation in both prose and block-tag bodies, while parsing
 * standard Javadoc/Groovydoc block tags (`@param`, `@return`, `@throws`, `@exception`, `@deprecated`,
 * `@since`, `@author`, `@see`) only outside fenced code blocks and HTML comments, and preserving
 * inline code spans.
 */
internal object MarkdownDocCommentParser {

    fun isMarkdownDocLine(line: String): Boolean {
        val trimmed = line.trimStart()
        return trimmed.startsWith(TRIPLE_SLASH) && !trimmed.startsWith(QUADRUPLE_SLASH)
    }

    fun collectPrecedingMarkdownDocLines(lines: List<String>, commentEndIndex: Int): List<String>? {
        if (commentEndIndex !in lines.indices || !isMarkdownDocLine(lines[commentEndIndex])) return null
        var startIndex = commentEndIndex
        while (startIndex > 0 && isMarkdownDocLine(lines[startIndex - 1])) {
            startIndex--
        }
        return lines.subList(startIndex, commentEndIndex + 1)
    }

    fun parse(rawLines: List<String>): Documentation {
        val stripped = rawLines
            .map(::stripTripleSlashPrefix)
            .dropWhile { it.isBlank() }
            .dropLastWhile { it.isBlank() }
        if (stripped.isEmpty()) return Documentation.EMPTY

        val (descriptionLines, blockTags) = splitDescriptionAndBlockTags(stripped)
        val rawDescription = descriptionLines.joinToString("\n").trimEnd()
        val description = InlineTagRenderer.renderPreservingInheritDoc(rawDescription)
        val summary = GroovyDocAdapter.extractSummary(description)
        return assembleDocumentation(summary, description, blockTags)
    }

    private fun stripTripleSlashPrefix(line: String): String {
        val afterSlashes = line.trimStart().removePrefix(TRIPLE_SLASH)
        return if (afterSlashes.startsWith(' ')) afterSlashes.substring(1) else afterSlashes
    }

    private fun splitDescriptionAndBlockTags(lines: List<String>): Pair<List<String>, List<RawBlockTag>> {
        val descriptionLines = mutableListOf<String>()
        val tags = mutableListOf<RawBlockTag>()
        var currentTag: RawBlockTag? = null
        var state = MarkdownScanState()

        for (line in lines) {
            val canStartTag = state.openFenceChar == null && !state.inHtmlComment
            val tagMatch = if (canStartTag) BLOCK_TAG_LINE_REGEX.matchEntire(line) else null
            if (tagMatch != null) {
                val tagName = tagMatch.groupValues[1]
                val tagRest = tagMatch.groupValues[2]
                currentTag = RawBlockTag(tagName, mutableListOf(tagRest))
                tags += currentTag
                val bodyStart = if (tagName == "param" || tagName == "throws" || tagName == "exception") {
                    LEADING_TOKEN_REGEX.matchEntire(tagRest.trim())?.groupValues?.get(2).orEmpty()
                } else {
                    tagRest
                }
                state = advanceScanState(state, bodyStart)
            } else {
                state = advanceScanState(state, line)
                if (currentTag != null) currentTag.lines += line else descriptionLines += line
            }
        }
        return descriptionLines to tags
    }

    @Suppress("CyclomaticComplexMethod")
    private fun assembleDocumentation(summary: String, description: String, tags: List<RawBlockTag>): Documentation {
        val params = LinkedHashMap<String, String>()
        val throwsDocs = LinkedHashMap<String, String>()
        val authors = mutableListOf<String>()
        val see = mutableListOf<String>()
        var returnDoc = ""
        var since = ""
        var deprecated = ""

        for (tag in tags) {
            when (tag.name) {
                "param" -> parseNamedTag(tag.lines)?.let { (key, body) -> params[key] = body }
                "throws", "exception" -> parseNamedTag(tag.lines)?.let { (key, body) -> throwsDocs[key] = body }
                "return" -> if (returnDoc.isEmpty()) returnDoc = renderTagBody(tag.lines)
                "since" -> if (since.isEmpty()) since = renderTagBody(tag.lines)
                "deprecated" -> if (deprecated.isEmpty()) deprecated = renderTagBody(tag.lines)
                "author" -> renderTagBody(tag.lines).takeIf { it.isNotEmpty() }?.let(authors::add)
                "see" -> renderTagBody(tag.lines).takeIf { it.isNotEmpty() }?.let(see::add)
            }
        }

        return Documentation(
            summary = summary,
            description = description,
            params = params,
            returnDoc = returnDoc,
            throws = throwsDocs,
            since = since,
            author = authors.joinToString(", "),
            deprecated = deprecated,
            see = see,
        )
    }

    private fun parseNamedTag(lines: List<String>): Pair<String, String>? {
        val firstLine = lines.firstOrNull()?.trim().orEmpty()
        val match = LEADING_TOKEN_REGEX.matchEntire(firstLine) ?: return null
        val name = match.groupValues[1]
        val firstRest = match.groupValues[2]
        val bodyLines = buildList {
            if (firstRest.isNotEmpty()) add(firstRest)
            addAll(lines.drop(1))
        }
        return name to renderTagBody(bodyLines)
    }

    private fun renderTagBody(lines: List<String>): String {
        val trimmed = lines.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
        if (trimmed.isEmpty()) return ""
        val joined = trimmed.joinToString("\n") { it.trimEnd() }
        return InlineTagRenderer.renderPreservingInheritDoc(joined)
    }

    private fun advanceScanState(state: MarkdownScanState, line: String): MarkdownScanState {
        if (state.openFenceChar != null) {
            val fence = FENCE_LINE_REGEX.matchEntire(line)
            val run = fence?.groupValues?.get(1)
            val closes = run != null &&
                run[0] == state.openFenceChar &&
                run.length >= state.openFenceLen &&
                fence.groupValues[2].trim().isEmpty()
            return if (closes) state.copy(openFenceChar = null, openFenceLen = 0) else state
        }
        if (!state.inHtmlComment) {
            val fence = FENCE_LINE_REGEX.matchEntire(line)
            val run = fence?.groupValues?.get(1)
            val opens = run != null && (run[0] != '`' || '`' !in fence.groupValues[2])
            if (opens) return state.copy(openFenceChar = run[0], openFenceLen = run.length)
        }
        return state.copy(inHtmlComment = advanceCommentState(state.inHtmlComment, line))
    }

    private fun advanceCommentState(startsInComment: Boolean, line: String): Boolean {
        var inComment = startsInComment
        var pos = 0
        while (pos < line.length) {
            when {
                inComment -> {
                    val close = line.indexOf("-->", pos)
                    if (close < 0) return true
                    inComment = false
                    pos = close + COMMENT_CLOSE_LEN
                }
                line[pos] == '`' -> pos = skipInlineBackticks(line, pos)
                line.startsWith("<!--", pos) && !isBackslashEscaped(line, pos) -> {
                    inComment = true
                    pos += COMMENT_OPEN_LEN
                }
                else -> pos++
            }
        }
        return inComment
    }

    private data class MarkdownScanState(
        val openFenceChar: Char? = null,
        val openFenceLen: Int = 0,
        val inHtmlComment: Boolean = false,
    )

    private class RawBlockTag(val name: String, val lines: MutableList<String>)
}

private fun skipInlineBackticks(line: String, start: Int): Int {
    var ticks = 0
    while (start + ticks < line.length && line[start + ticks] == '`') ticks++
    if (isBackslashEscaped(line, start)) return start + ticks
    var pos = start + ticks
    while (pos < line.length) {
        if (line[pos] == '`') {
            var run = 0
            while (pos + run < line.length && line[pos + run] == '`') run++
            if (run == ticks) return pos + run
            pos += run
        } else {
            pos++
        }
    }
    return start + ticks
}

private fun isBackslashEscaped(text: String, index: Int): Boolean {
    var count = 0
    var i = index - 1
    while (i >= 0 && text[i] == '\\') {
        count++
        i--
    }
    return count % 2 == 1
}
