// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.documentation

private const val TRIPLE_SLASH = "///"
private const val QUADRUPLE_SLASH = "////"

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
 * `@since`, `@author`, `@see`) only outside fenced code blocks and preserving inline code spans.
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
        var openFenceChar: Char? = null
        var openFenceLen = 0

        for (line in lines) {
            val fence = FENCE_LINE_REGEX.matchEntire(line)
            val tagMatch = if (openFenceChar == null) BLOCK_TAG_LINE_REGEX.matchEntire(line) else null
            if (tagMatch != null) {
                currentTag = RawBlockTag(tagMatch.groupValues[1], mutableListOf(tagMatch.groupValues[2]))
                tags += currentTag
            } else {
                val (nextChar, nextLen) = updateFenceState(fence, openFenceChar, openFenceLen)
                openFenceChar = nextChar
                openFenceLen = nextLen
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

    private fun updateFenceState(fence: MatchResult?, openChar: Char?, openLen: Int): Pair<Char?, Int> {
        val run = fence?.groupValues?.get(1) ?: return openChar to openLen
        val info = fence.groupValues[2]
        return when {
            openChar != null && run[0] == openChar && run.length >= openLen && info.trim().isEmpty() -> null to 0
            openChar == null && (run[0] != '`' || '`' !in info) -> run[0] to run.length
            else -> openChar to openLen
        }
    }

    private class RawBlockTag(val name: String, val lines: MutableList<String>)
}
