// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers

import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex

/** A caret at the start of an argument of a call that is still open: its `(` and the argument's index. */
internal data class OpenCallCaret(val openParen: Int, val argumentIndex: Int) {
    companion object {
        /** Null unless [offset] is directly after the `(` or after a `,` of the innermost call open there. */
        fun at(source: String, offset: Int, tokens: GroovyTokenIndex): OpenCallCaret? {
            val openParen = innermostOpenParen(source, offset, tokens) ?: return null
            return argumentIndexAt(source, openParen, offset, tokens)?.let { OpenCallCaret(openParen, it) }
        }
    }
}

private fun GroovyTokenIndex.isCode(source: String, at: Int): Boolean =
    !source[at].isWhitespace() && !isInCommentOrString(at)

/** The `(` that is still open at [offset] and encloses it most closely; null inside `[` or `{`, or unbalanced. */
private fun innermostOpenParen(source: String, offset: Int, tokens: GroovyTokenIndex): Int? {
    val open = ArrayDeque<Int>()
    for (at in (0 until offset).asSequence().filter { tokens.isCode(source, it) }) {
        when (source[at]) {
            '(', '[', '{' -> open.addLast(at)
            ')', ']', '}' -> open.removeLastOrNull() ?: return null
        }
    }
    return open.lastOrNull()?.takeIf { source[it] == '(' }
}

/**
 * The index of the argument that starts at [offset]: the commas of this call written before it. Null when the last
 * thing written is neither the `(` nor a `,` of this call, so the caret is inside an argument, a string or a comment.
 */
private fun argumentIndexAt(source: String, openParen: Int, offset: Int, tokens: GroovyTokenIndex): Int? {
    val written = (openParen + 1 until offset).filterNot { source[it].isWhitespace() }
    val code = written.filter { tokens.isCode(source, it) }
    var depth = 0
    var commas = 0
    for (at in code) {
        when (source[at]) {
            '(', '[', '{' -> depth++
            ')', ']', '}' -> depth--
            ',' -> if (depth == 0) commas++
        }
    }
    val last = written.lastOrNull()
    val startsArgument = last == null || (source[last] == ',' && last == code.lastOrNull())
    return commas.takeIf { startsArgument }
}
