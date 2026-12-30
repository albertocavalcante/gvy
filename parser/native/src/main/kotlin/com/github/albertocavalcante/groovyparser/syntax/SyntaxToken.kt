// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.syntax

import groovyjarjarantlr4.v4.runtime.CharStreams
import groovyjarjarantlr4.v4.runtime.Token
import org.apache.groovy.parser.antlr4.GroovyLangLexer
import org.apache.groovy.parser.antlr4.GroovyLexer
import org.apache.groovy.parser.antlr4.GroovySyntaxError

/** A lexer token on the default channel: UTF-16 offsets, [end] exclusive; [newlineBefore] after a line break. */
internal data class SyntaxToken(
    val type: Int,
    val start: Int,
    val end: Int,
    val newlineBefore: Boolean,
)

/**
 * One lexer pass over [source], without comments or whitespace.
 *
 * Offsets are UTF-16, converted from the lexer's code points. Newline tokens are not kept (a comment also lexes
 * as one); each token records whether a newline came right before it, because only the switch
 * expression check depends on a line break. Lexing stops silently at the first lexer error: the source already
 * parsed, so this is only a guard against a lexer that disagrees with the parser.
 */
internal fun lexSyntaxTokens(source: String): List<SyntaxToken> {
    val lexer = GroovyLangLexer(CharStreams.fromString(source))
    lexer.removeErrorListeners()
    val tokens = mutableListOf<SyntaxToken>()
    val utf16 = codePointOffsets(source)
    var newline = false
    try {
        while (true) {
            val token = lexer.nextToken()
            if (token.type == Token.EOF) break
            if (token.type == GroovyLexer.NL) {
                newline = true
            } else if (token.channel == Token.DEFAULT_CHANNEL) {
                val start = utf16?.getOrNull(token.startIndex) ?: token.startIndex
                val end = utf16?.getOrNull(token.stopIndex + 1) ?: (token.stopIndex + 1)
                tokens += SyntaxToken(token.type, start, end, newline)
                newline = false
            }
        }
    } catch (_: GroovySyntaxError) {
        // The lexer rejected text the parser accepted; report what was lexed so far rather than nothing.
    }
    return tokens
}

/**
 * The lexer's character stream counts code points, so its token indexes drift from UTF-16 offsets after any
 * character outside the basic plane. Maps a code point index to its UTF-16 offset in one forward pass, or `null`
 * when the source has no surrogate pairs and the two agree.
 */
private fun codePointOffsets(source: String): IntArray? {
    if (source.none { it.isSurrogate() }) return null
    val offsets = IntArray(source.codePointCount(0, source.length) + 1)
    var utf16 = 0
    var index = 0
    while (utf16 < source.length) {
        offsets[index++] = utf16
        utf16 += Character.charCount(source.codePointAt(utf16))
    }
    offsets[index] = utf16
    return offsets
}

internal val NAME_TOKENS: Set<Int> = setOf(GroovyLexer.Identifier, GroovyLexer.CapitalizedIdentifier)
internal val OPENER_TOKENS: Set<Int> = setOf(GroovyLexer.LPAREN, GroovyLexer.LBRACK, GroovyLexer.LBRACE)
internal val CLOSER_TOKENS: Set<Int> = setOf(GroovyLexer.RPAREN, GroovyLexer.RBRACK, GroovyLexer.RBRACE)

/** The index of the token that closes the bracket at [open], or `null` when the source ends first. */
internal fun List<SyntaxToken>.matchingCloseIndex(open: Int): Int? {
    var depth = 0
    for (j in open until size) {
        val type = this[j].type
        if (type in OPENER_TOKENS) depth++
        if (type in CLOSER_TOKENS && --depth == 0) return j
    }
    return null
}
