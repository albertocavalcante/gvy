// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.api

import groovyjarjarantlr4.v4.runtime.Token
import org.apache.groovy.parser.antlr4.GroovyLangLexer
import org.apache.groovy.parser.antlr4.GroovyLexer
import org.apache.groovy.parser.antlr4.GroovySyntaxError
import java.io.StringReader

/**
 * Measures how deeply Groovy source nests `{` / `(` / `[`, so a caller can refuse text that the Groovy parser
 * would need minutes of CPU for, or overflow its stack on, before handing it over.
 *
 * Depth is counted from Groovy's own lexer, so GString interpolation (`"${ ... }"`), slashy and dollar-slashy
 * strings, triple-quoted strings and comments are tokenised exactly as the parser will see them; a hand-written
 * scan is unsound for those. Brackets are recognised by the last character of short punctuation tokens, so
 * compound openers such as `?[` count too. The scan is linear and does not recurse, so it is safe on hostile input.
 */
object GroovySourceNesting {
    /** A position in the scanned text: [line] is 1-based, [column] is 0-based. */
    data class Position(val line: Int, val column: Int)

    /** The lexer's complaint about text it cannot tokenise; [line] and [column] are 1-based when reported, else 0. */
    data class LexError(val message: String?, val line: Int, val column: Int)

    /**
     * Result of [scan].
     *
     * @property maxDepth deepest nesting seen; when a limit was given, the scan stops at the first opener past it,
     * so this is then the limit plus one.
     * @property exceededAt the opener that first went past the limit, or null when none did.
     * @property lexError set when the text cannot be tokenised; [maxDepth] and [exceededAt] then cover only the text
     * before it. The compiler, not this lexer, reports syntax errors, so a caller that wants the compiler's
     * diagnostics proceeds when [exceededAt] is null.
     */
    data class Scan(val maxDepth: Int, val exceededAt: Position? = null, val lexError: LexError? = null)

    /** Deepest nesting in [text]; see [scan]. */
    fun maxDepth(text: String): Int = scan(text).maxDepth

    /** Scans [text], stopping early at the first opener deeper than [limit] (no early stop by default). */
    fun scan(text: String, limit: Int = Int.MAX_VALUE): Scan {
        val lexer = GroovyLangLexer(StringReader(text))
        lexer.removeErrorListeners()
        val depth = DepthCounter()
        return try {
            generateSequence { lexer.nextToken() }
                .takeWhile { it.type != Token.EOF }
                .filter { it.channel == Token.DEFAULT_CHANNEL }
                .firstOrNull { depth.accept(it) > limit }
                .let { Scan(depth.max, it?.let(::positionOf)) }
        } catch (e: GroovySyntaxError) {
            Scan(depth.max, lexError = LexError(e.message, e.line, e.column))
        }
    }

    /** Running nesting depth over the default-channel tokens of one text. */
    private class DepthCounter {
        private var depth = 0
        var max = 0
            private set

        /** Feeds [token] and returns the depth after it. */
        fun accept(token: Token): Int {
            when {
                token.type == GroovyLexer.GStringPart -> {
                    if (token.text.startsWith("}")) close()
                    if (token.text.endsWith("{")) open()
                }
                isShortPunctuation(token) && token.text.last() in "([{" -> open()
                isShortPunctuation(token) && token.text.last() in ")]}" -> close()
            }
            return depth
        }

        private fun open() {
            max = maxOf(max, ++depth)
        }

        private fun close() {
            depth = maxOf(0, depth - 1)
        }

        private fun isShortPunctuation(token: Token): Boolean = token.type != GroovyLexer.StringLiteral &&
            token.text.isNotEmpty() && token.text.length <= MAX_PUNCTUATION_LENGTH
    }

    private fun positionOf(token: Token) = Position(token.line, token.charPositionInLine)

    private const val MAX_PUNCTUATION_LENGTH = 3
}
