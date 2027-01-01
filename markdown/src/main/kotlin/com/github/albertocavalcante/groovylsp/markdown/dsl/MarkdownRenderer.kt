// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovylsp.markdown.dsl

private const val MIN_HEADER_LEVEL = 1
private const val MAX_HEADER_LEVEL = 6
private const val SECTION_HEADER_LEVEL = 3
private val TABLE_LINE_BREAKS = Regex("""(?:\r\n|\r|\n)+""")

/**
 * Renders MarkdownContent to markdown string
 */
fun MarkdownContent.render(): String = when (this) {
    is MarkdownContent.Text -> value
    is MarkdownContent.Code -> "```$language\n$value\n```"
    is MarkdownContent.Markdown -> value
    is MarkdownContent.Section -> {
        val contentStr = content.joinToString("\n\n") { item: MarkdownContent -> item.render() }
        "${"#".repeat(SECTION_HEADER_LEVEL)} $title\n\n$contentStr"
    }

    is MarkdownContent.Header -> "#".repeat(level.coerceIn(MIN_HEADER_LEVEL, MAX_HEADER_LEVEL)) + " " + value
    is MarkdownContent.List -> items.joinToString("\n") { "- $it" }
    is MarkdownContent.KeyValue -> pairs.joinToString("\n") { "**${it.first}**: ${it.second}" }
    is MarkdownContent.Table -> buildString {
        append("| ${headers.joinToString(" | ", transform = ::escapeTableCell)} |\n")
        append("| ${headers.joinToString(" | ") { "---" }} |\n")
        rows.forEach { row ->
            append("| ${row.joinToString(" | ", transform = ::escapeTableCell)} |\n")
        }
    }.trim()

    is MarkdownContent.Link -> "[$text]($url)"
}

private fun escapeTableCell(cell: String): String {
    val singleLine = TABLE_LINE_BREAKS.replace(cell, " ")
    return buildString(singleLine.length) {
        var escaped = false
        for (ch in singleLine) {
            when (ch) {
                '\\' -> {
                    escaped = !escaped
                    append(ch)
                }

                '|' -> {
                    if (!escaped) {
                        append('\\')
                    }
                    escaped = false
                    append(ch)
                }

                else -> {
                    escaped = false
                    append(ch)
                }
            }
        }
    }
}
