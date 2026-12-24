// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.syntax

import groovyjarjarantlr4.v4.runtime.CharStreams
import groovyjarjarantlr4.v4.runtime.Token
import org.apache.groovy.parser.antlr4.GroovyLangLexer
import org.apache.groovy.parser.antlr4.GroovyLexer
import org.apache.groovy.parser.antlr4.GroovySyntaxError

/** A lexer token on the default channel: UTF-16 offsets, [end] exclusive; [newlineBefore] after a line break. */
internal data class SyntaxToken(val type: Int, val start: Int, val end: Int, val newlineBefore: Boolean)

/**
 * One lexer pass over [source], without comments or whitespace.
 *
 * Newline tokens are not kept; each token records whether a newline came right before it, because only the switch
 * expression check depends on a line break. Lexing stops silently at the first lexer error: the source already
 * parsed, so this is only a guard against a lexer that disagrees with the parser.
 */
internal fun lexSyntaxTokens(source: String): List<SyntaxToken> {
    val lexer = GroovyLangLexer(CharStreams.fromString(source))
    lexer.removeErrorListeners()
    val tokens = mutableListOf<SyntaxToken>()
    var newline = false
    try {
        while (true) {
            val token = lexer.nextToken()
            if (token.type == Token.EOF) break
            if (token.type == GroovyLexer.NL) {
                newline = true
            } else if (token.channel == Token.DEFAULT_CHANNEL) {
                tokens += SyntaxToken(token.type, token.startIndex, token.stopIndex + 1, newline)
                newline = false
            }
        }
    } catch (_: GroovySyntaxError) {
        // The lexer rejected text the parser accepted; report what was lexed so far rather than nothing.
    }
    return tokens
}
