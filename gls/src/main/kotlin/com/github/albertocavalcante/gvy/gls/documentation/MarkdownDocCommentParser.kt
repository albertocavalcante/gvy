// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.documentation

import com.github.albertocavalcante.groovyparser.ast.groovydoc.Groovydoc
import com.github.albertocavalcante.groovyparser.ast.groovydoc.GroovydocDescription

private const val TRIPLE_SLASH = "///"
private const val QUADRUPLE_SLASH = "////"

private val BLOCK_TAG_LINE_REGEX = Regex(
    """^\s*@(param|return|throws|exception|deprecated|since|author|see)(?:\s+(.*))?$""",
)
private val FENCE_LINE_REGEX = Regex("""^[ ]{0,3}(`{3,}|~{3,})([^\n]*)$""")

/**
 * Compiler-free parser for Groovy 6 `///` triple-slash Markdown documentation comments.
 *
 * Strips `///` plus at most one optional leading space per line so nested Markdown lists and fenced
 * code blocks preserve their exact indentation, while still parsing standard Javadoc/Groovydoc block
 * tags (`@param`, `@return`, `@throws`, `@exception`, `@deprecated`, `@since`, `@author`, `@see`)
 * appearing outside code fences.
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

        val (descriptionLines, tagLines) = splitDescriptionAndBlockTags(stripped)
        val rawDescription = descriptionLines.joinToString("\n").trimEnd()
        val parsedDesc = GroovyDocAdapter.toDocumentation(
            Groovydoc(description = GroovydocDescription.parseText(rawDescription)),
        )
        val parsedTags = if (tagLines.isEmpty()) {
            Documentation.EMPTY
        } else {
            GroovyDocAdapter.toDocumentation(Groovydoc.parse(tagLines.joinToString("\n")))
        }

        return Documentation(
            summary = parsedDesc.summary,
            description = parsedDesc.description,
            params = parsedTags.params,
            returnDoc = parsedTags.returnDoc,
            throws = parsedTags.throws,
            since = parsedTags.since,
            author = parsedTags.author,
            deprecated = parsedTags.deprecated,
            see = parsedTags.see,
        )
    }

    private fun stripTripleSlashPrefix(line: String): String {
        val afterSlashes = line.trimStart().removePrefix(TRIPLE_SLASH)
        return if (afterSlashes.startsWith(' ')) afterSlashes.substring(1) else afterSlashes
    }

    private fun splitDescriptionAndBlockTags(lines: List<String>): Pair<List<String>, List<String>> {
        val descriptionLines = mutableListOf<String>()
        val tagLines = mutableListOf<String>()
        var inTags = false
        var openFenceChar: Char? = null
        var openFenceLen = 0

        for (line in lines) {
            val fence = FENCE_LINE_REGEX.matchEntire(line)
            if (openFenceChar != null) {
                if (closesMarkdownFence(fence, openFenceChar, openFenceLen)) {
                    openFenceChar = null
                    openFenceLen = 0
                }
            } else if (!inTags && opensMarkdownFence(fence)) {
                val fenceRun = requireNotNull(fence).groupValues[1]
                openFenceChar = fenceRun[0]
                openFenceLen = fenceRun.length
            } else if (!inTags && BLOCK_TAG_LINE_REGEX.matches(line)) {
                inTags = true
            }

            if (inTags) {
                tagLines += line.trim()
            } else {
                descriptionLines += line
            }
        }
        return descriptionLines to tagLines
    }

    private fun opensMarkdownFence(fence: MatchResult?): Boolean {
        val run = fence?.groupValues?.get(1) ?: return false
        val info = fence.groupValues[2]
        return run[0] != '`' || '`' !in info
    }

    private fun closesMarkdownFence(fence: MatchResult?, openChar: Char, openLen: Int): Boolean {
        val run = fence?.groupValues?.get(1) ?: return false
        return run[0] == openChar && run.length >= openLen && fence.groupValues[2].trim().isEmpty()
    }
}
