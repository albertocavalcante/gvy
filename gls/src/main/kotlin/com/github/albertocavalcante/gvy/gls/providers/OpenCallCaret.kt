// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers

import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex

/** Finds the call that is still open at a caret placed where one of its arguments starts. */
internal object OpenCallCaret {
    /**
     * The offset of the `(` of the innermost call open at [offset]. Null unless the last code before the caret is
     * that `(` or a `,` directly inside it; whitespace and comments in between do not count, a string does.
     */
    fun openParenAt(source: String, offset: Int, tokens: GroovyTokenIndex): Int? {
        // Checked first: most carets are not at the start of an argument, and the scan below reads the whole prefix.
        val last = lastCodeBefore(source, offset, tokens)?.takeIf { source[it] == '(' || source[it] == ',' }
        val openParen = last?.let { innermostOpenParen(source, offset, tokens) }
        return openParen?.takeIf { source[last] == ',' || last == it }
    }

    private fun lastCodeBefore(source: String, offset: Int, tokens: GroovyTokenIndex): Int? {
        var at = offset - 1
        while (at >= 0 && (source[at].isWhitespace() || tokens.isInComment(at))) at--
        return at.takeIf { it >= 0 && !tokens.isInString(it) }
    }

    /** The `(` that is still open at [offset] and encloses it most closely; null inside `[` or `{`, or unbalanced. */
    private fun innermostOpenParen(source: String, offset: Int, tokens: GroovyTokenIndex): Int? {
        val open = ArrayDeque<Int>()
        for (at in (0 until offset).asSequence().filterNot { tokens.isInCommentOrString(it) }) {
            when (source[at]) {
                '(', '[', '{' -> open.addLast(at)
                ')', ']', '}' -> open.removeLastOrNull() ?: return null
            }
        }
        return open.lastOrNull()?.takeIf { source[it] == '(' }
    }
}
