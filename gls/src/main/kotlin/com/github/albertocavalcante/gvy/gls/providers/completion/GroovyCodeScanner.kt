// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

/**
 * Minimal single-pass lexer that separates Groovy code from string literals and comments. It is a
 * heuristic for text that may not parse (the cursor is usually mid-edit): it understands quotes,
 * triple quotes, escapes, `//` and block comments, but not slashy or dollar-slashy strings.
 */
internal object GroovyCodeScanner {
    /** True when the text before [position] ends inside an unterminated string literal. */
    fun isInsideString(text: String, position: Int): Boolean {
        if (text.isEmpty() || position <= 0) return false
        return scan(text.substring(0, position.coerceIn(0, text.length)), StringBuilder())
    }

    /**
     * True when [position] falls inside a string literal, line comment, or block comment.
     * Single-pass lexical scan that ignores comment markers occurring inside string literals.
     */
    fun isInCommentOrString(text: String, position: Int): Boolean {
        val limit = position.coerceIn(0, text.length)
        if (limit == 0) return false
        val cursor = ScanCursor()
        while (cursor.index < limit && !cursor.inComment) {
            val open = cursor.delimiter
            if (open == null) {
                stepCode(text, limit, cursor)
            } else {
                stepString(text, limit, cursor, open)
            }
        }
        return cursor.inComment || cursor.delimiter != null
    }

    private class ScanCursor(var index: Int = 0, var delimiter: String? = null, var inComment: Boolean = false)

    private fun stepCode(text: String, limit: Int, cursor: ScanCursor) {
        val i = cursor.index
        when {
            text.startsWith("//", i) -> {
                val newline = text.indexOf('\n', i)
                cursor.inComment = newline < 0 || newline >= limit
                cursor.index = if (cursor.inComment) limit else newline + 1
            }
            text.startsWith("/*", i) -> {
                val close = text.indexOf("*/", i + 2)
                cursor.inComment = close < 0 || close + 2 > limit
                cursor.index = if (cursor.inComment) limit else close + 2
            }
            else -> {
                val nextDelimiter = stringDelimiterAt(text, i)
                cursor.delimiter = nextDelimiter
                cursor.index = i + (nextDelimiter?.length ?: 1)
            }
        }
    }

    private fun stepString(text: String, limit: Int, cursor: ScanCursor, open: String) {
        val i = cursor.index
        when {
            text[i] == '\\' -> cursor.index = i + 2
            open.length == 1 && text[i] == '\n' -> {
                cursor.delimiter = null
                cursor.index = i + 1
            }
            i + open.length <= limit && text.startsWith(open, i) -> {
                cursor.delimiter = null
                cursor.index = i + open.length
            }
            else -> cursor.index = i + 1
        }
    }

    /** [text] without comments; strings are left intact, so `"http://x"` is not mistaken for a comment. */
    fun stripComments(text: String): String = StringBuilder().also { scan(text, it) }.toString()

    private class Step(val next: Int, val delimiter: String?)

    private fun scan(text: String, code: StringBuilder): Boolean {
        var delimiter: String? = null
        var i = 0
        while (i < text.length) {
            val open = delimiter
            val step = if (open == null) codeStep(text, i, code) else stringStep(text, i, open, code)
            delimiter = step.delimiter
            i = step.next
        }
        return delimiter != null
    }

    private fun codeStep(text: String, i: Int, code: StringBuilder): Step = when {
        text.startsWith("//", i) -> Step(text.indexOf('\n', i).let { if (it < 0) text.length else it }, null)
        text.startsWith("/*", i) -> Step(text.indexOf("*/", i + 2).let { if (it < 0) text.length else it + 2 }, null)
        else -> {
            val delimiter = stringDelimiterAt(text, i)
            val length = delimiter?.length ?: 1
            code.append(text, i, i + length)
            Step(i + length, delimiter)
        }
    }

    private fun stringStep(text: String, i: Int, open: String, code: StringBuilder): Step = when {
        text[i] == '\\' -> {
            code.append(text, i, minOf(i + 2, text.length))
            Step(i + 2, open)
        }

        text.startsWith(open, i) -> {
            code.append(open)
            Step(i + open.length, null)
        }

        else -> {
            code.append(text[i])
            Step(i + 1, open)
        }
    }

    private fun stringDelimiterAt(text: String, i: Int): String? = when {
        text.startsWith("'''", i) -> "'''"
        text.startsWith("\"\"\"", i) -> "\"\"\""
        text[i] == '\'' -> "'"
        text[i] == '"' -> "\""
        else -> null
    }
}
