// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.syntax

import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxFeature
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxFeatures
import org.apache.groovy.parser.antlr4.GroovyLexer

/**
 * Finds the constructs whose spelling is the evidence: a number that starts with `.`, the `<..` ranges, the `new`
 * after a dot of an inner class creation and the `&` cast of a lambda. Groovy 4's AST either keeps no trace of them
 * or reads them as something else, so the lexer tokens are the only source.
 *
 * Unlike the keyword features of [TokenSyntaxScan], these tokens are never names: `new` after a dot is checked by what
 * follows it, and a floating-point or range token cannot be a member.
 */
internal class ShapeSyntaxScan(
    private val source: String,
    private val tokens: List<SyntaxToken>,
    private val lines: SourceLines,
    private val sink: (GroovySyntaxFeature, SourceRange) -> Unit,
) {
    fun scan() {
        tokens.indices.forEach { i ->
            val token = tokens[i]
            when (token.type) {
                GroovyLexer.FloatingPointLiteral ->
                    if (source[token.start] == '.') report(GroovySyntaxFeatures.DECIMAL_NO_LEADING_ZERO, token)
                GroovyLexer.RANGE_EXCLUSIVE_LEFT, GroovyLexer.RANGE_EXCLUSIVE_FULL ->
                    report(GroovySyntaxFeatures.RANGE_EXCLUSIVE_LEFT, token)
                GroovyLexer.NEW -> if (isInnerCreation(i)) report(GroovySyntaxFeatures.INNER_CLASS_NEW, token)
                GroovyLexer.LPAREN -> scanIntersectionCast(i)
            }
        }
    }

    /** `.new Name(` or `.new Name<`: a creator after a dot. A property called `new` has no name after it. */
    private fun isInnerCreation(i: Int): Boolean {
        val hasName = tokens.getOrNull(i + 1)?.let { it.type in NAME_TOKENS && !it.newlineBefore } == true
        if (!hasName) return false
        val after = tokens.getOrNull(i + 2)?.type
        return tokens.getOrNull(i - 1)?.type == GroovyLexer.DOT &&
            (after == GroovyLexer.LPAREN || after == GroovyLexer.LT)
    }

    /**
     * `(Runnable & Serializable) () -> {}`: a parenthesised list of type names joined by `&`, directly followed by a
     * lambda head, which is parameters in parentheses and an arrow. Groovy 4 reads the cast as a call on `&`, but a
     * lambda after a parenthesised `&` is never valid before 3.0. A closure after it is valid on every level.
     */
    private fun scanIntersectionCast(i: Int) {
        val close = tokens.matchingCloseIndex(i) ?: return
        val inside = tokens.subList(i + 1, close)
        val isTypeList = inside.any { it.type == GroovyLexer.BITAND } &&
            inside.all { it.type in NAME_TOKENS || it.type == GroovyLexer.DOT || it.type == GroovyLexer.BITAND }
        val hasHead = tokens.getOrNull(close + 1)?.type == GroovyLexer.LPAREN
        val headClose = if (hasHead) tokens.matchingCloseIndex(close + 1) else null
        if (isTypeList && headClose != null && tokens.getOrNull(headClose + 1)?.type == GroovyLexer.ARROW) {
            sink(GroovySyntaxFeatures.INTERSECTION_CAST_LAMBDA, lines.range(tokens[i].start, tokens[close].end))
        }
    }

    private fun report(feature: GroovySyntaxFeature, token: SyntaxToken) {
        sink(feature, lines.range(token.start, token.end))
    }
}
