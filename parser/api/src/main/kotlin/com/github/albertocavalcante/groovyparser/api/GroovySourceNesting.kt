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
    /** A position in the scanned text: [line] is 1-based, [column] is a 0-based UTF-16 offset within the line. */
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

    /**
     * Scans [text], stopping early at the first opener deeper than [limit] (no early stop by default).
     * [checkCancelled] is called every [CANCELLATION_CHECK_INTERVAL] tokens and may throw to abandon the scan.
     */
    fun scan(text: String, limit: Int = Int.MAX_VALUE, checkCancelled: () -> Unit = {}): Scan {
        val lexer = GroovyLangLexer(StringReader(text))
        lexer.removeErrorListeners()
        val depth = DepthCounter()
        return try {
            var tokens = 0
            generateSequence { nextToken(lexer) }
                .takeWhile { it.type != Token.EOF }
                .onEach { if (++tokens % CANCELLATION_CHECK_INTERVAL == 0) checkCancelled() }
                .filter { it.channel == Token.DEFAULT_CHANNEL }
                .firstOrNull { depth.accept(it) > limit }
                .let { Scan(depth.max, it?.let { token -> positionOf(text, token) }) }
        } catch (e: LexFailure) {
            Scan(depth.max, lexError = LexError(e.message, e.line, e.column))
        }
    }

    /** A lexer failure, carried out of the token sequence so that only the lexer's own exceptions become data. */
    private class LexFailure(
        message: String?,
        val line: Int,
        val column: Int,
        cause: Throwable,
    ) : RuntimeException(message, cause)

    /**
     * The next token. Any exception of the lexer itself becomes a [LexFailure]: mid-typing input (an unterminated
     * string or `${` at a newline) raises ANTLR's `LexerNoViableAltException` as well as Groovy's own
     * [GroovySyntaxError], and the scan must report both as data. An exception from the caller's cancellation check
     * is not thrown from here, so it still propagates.
     */
    @Suppress("TooGenericExceptionCaught") // the lexer raises ANTLR RecognitionExceptions of several kinds
    private fun nextToken(lexer: GroovyLangLexer): Token? = try {
        lexer.nextToken()
    } catch (e: GroovySyntaxError) {
        throw LexFailure(e.message, e.line, e.column, e)
    } catch (e: RuntimeException) {
        throw LexFailure(e.message ?: e.javaClass.simpleName, lexer.line, lexer.charPositionInLine, e)
    }

    /** Running nesting depth over the default-channel tokens of one text. */
    private class DepthCounter {
        private var depth = 0
        var max = 0
            private set

        /** Feeds [token] and returns the depth after it. */
        fun accept(token: Token): Int {
            if (token.type == GroovyLexer.StringLiteral) return depth

            // ANTLR can materialize a new string on every request for the same token's text.
            val text = token.text
            if (token.type == GroovyLexer.GStringPart) {
                if (text.startsWith("}")) close()
                if (text.endsWith("{")) open()
            } else if (text.length in 1..MAX_PUNCTUATION_LENGTH) {
                when (text.last()) {
                    '(', '[', '{' -> open()
                    ')', ']', '}' -> close()
                }
            }
            return depth
        }

        private fun open() {
            max = maxOf(max, ++depth)
        }

        private fun close() {
            depth = maxOf(0, depth - 1)
        }
    }

    /** The lexer counts code points; editors count UTF-16 units, so an astral character before the opener shifts it. */
    private fun positionOf(text: String, token: Token): Position {
        var lineStart = 0
        repeat(token.line - 1) { lineStart = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it + 1 } }
        val opener = runCatching { text.offsetByCodePoints(lineStart, token.charPositionInLine) }
            .getOrDefault(lineStart + token.charPositionInLine)
        return Position(token.line, opener - lineStart)
    }

    private const val MAX_PUNCTUATION_LENGTH = 3

    /** Tokens between two calls of the cancellation check. */
    const val CANCELLATION_CHECK_INTERVAL = 1024
}
