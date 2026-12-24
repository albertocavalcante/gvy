// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.syntax

import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxFeature
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxFeatures
import org.apache.groovy.parser.antlr4.GroovyLexer
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ModuleNode

/**
 * Finds the constructs Groovy 4's AST erases, from one lexer pass.
 *
 * - `var x`, a `try (` resource list, `default` interface methods and `switch` arrows leave nothing in the AST that
 *   tells them from `def x`, a plain `try`, a trait method and a closure arrow.
 * - `record`, `sealed`, `non-sealed` and `permits` are contextual keywords, so a token alone cannot tell them from
 *   identifiers; they count only inside the header of a class the AST shows is a record or sealed.
 */
internal class TokenSyntaxScan(
    private val tokens: List<SyntaxToken>,
    private val lines: SourceLines,
    private val sink: (GroovySyntaxFeature, SourceRange) -> Unit,
) {
    fun scanTokens() {
        tokens.indices.forEach { i ->
            when (tokens[i].type) {
                GroovyLexer.VAR -> scanVar(i)
                GroovyLexer.TRY -> scanTryResources(i)
                GroovyLexer.DEFAULT -> scanDefault(i)
                GroovyLexer.CASE -> scanCaseArrow(i)
                GroovyLexer.SWITCH -> scanSwitchExpression(i)
            }
        }
    }

    fun scanClassHeaders(module: ModuleNode) {
        module.classes.forEach(::scanClassHeader)
    }

    /** `var x`: `var` followed by a name. `def var = 1`, `var.size()` and `var(1)` use `var` as an ordinary name. */
    private fun scanVar(i: Int) {
        if (tokens.getOrNull(i + 1)?.type in NAMES) report(GroovySyntaxFeatures.VAR_DECLARATION, tokens[i])
    }

    /** `try (` opens a resource list; the finding covers the parenthesised list. */
    private fun scanTryResources(i: Int) {
        val open = tokens.getOrNull(i + 1)?.takeIf { it.type == GroovyLexer.LPAREN } ?: return
        val close = matchingClose(i + 1) ?: open
        sink(GroovySyntaxFeatures.TRY_WITH_RESOURCES, lines.range(open.start, close.end))
    }

    /**
     * An interface `default` method. `default` is also the switch label (followed by `:` or `->`) and the annotation
     * member default (after the `)` of the member), so neither counts.
     */
    private fun scanDefault(i: Int) {
        val next = tokens.getOrNull(i + 1)?.type
        val previous = tokens.getOrNull(i - 1)?.type
        val isLabel = next == GroovyLexer.COLON || next == GroovyLexer.ARROW
        when {
            next == GroovyLexer.ARROW -> report(GroovySyntaxFeatures.SWITCH_ARROW, tokens[i + 1])
            !isLabel && previous != GroovyLexer.RPAREN -> report(
                GroovySyntaxFeatures.INTERFACE_DEFAULT_METHOD,
                tokens[i],
            )
        }
    }

    /** `case x ->` and `default ->`: the first `->` at the label's own nesting level, before any `:`. */
    private fun scanCaseArrow(i: Int) {
        var depth = 0
        var pendingTernaries = 0
        for (j in i + 1 until tokens.size) {
            val type = tokens[j].type
            when {
                type in OPENERS -> depth++
                type in CLOSERS -> if (--depth < 0) return
                depth > 0 -> Unit
                type == GroovyLexer.QUESTION -> pendingTernaries++
                type == GroovyLexer.COLON -> if (pendingTernaries-- == 0) return
                type == GroovyLexer.ARROW -> return report(GroovySyntaxFeatures.SWITCH_ARROW, tokens[j])
            }
        }
    }

    /**
     * A `switch` that does not start a statement is a value. After a line break it starts a statement unless the line
     * before cannot end one (it ends in `=`, `,`, `(`, `[` or `?`); the arrow form is reported separately.
     */
    private fun scanSwitchExpression(i: Int) {
        val previous = tokens.getOrNull(i - 1)?.type ?: return
        val continuesLine = !tokens[i].newlineBefore || previous in LINE_CONTINUATIONS
        if (previous !in STATEMENT_BOUNDARIES &&
            continuesLine
        ) {
            report(GroovySyntaxFeatures.SWITCH_EXPRESSION, tokens[i])
        }
    }

    private fun scanClassHeader(node: ClassNode) {
        val start = lines.offsetOf(node.lineNumber, node.columnNumber) ?: return
        val annotations = node.annotations.map { it.classNode.name }.toSet()
        val isRecord = node.isRecord || RECORD_ANNOTATION in annotations
        val isSealed = SEALED_ANNOTATION in annotations
        val isNonSealed = NON_SEALED_ANNOTATION in annotations
        if (!isRecord && !isSealed && !isNonSealed) return

        val first = tokens.indexOfFirst { it.start >= start }.takeIf { it >= 0 } ?: return
        val header = headerTokens(first)
        header.firstOrNull { it.type == GroovyLexer.RECORD }
            ?.takeIf { isRecord }?.let { report(GroovySyntaxFeatures.RECORD, it) }
        header.firstOrNull { it.type == GroovyLexer.SEALED }
            ?.takeIf { isSealed }?.let { report(GroovySyntaxFeatures.SEALED, it) }
        header.firstOrNull { it.type == GroovyLexer.NON_SEALED }
            ?.takeIf { isNonSealed }?.let { report(GroovySyntaxFeatures.NON_SEALED, it) }
        header.firstOrNull { it.type == GroovyLexer.PERMITS }
            ?.takeIf { isSealed }?.let { reportPermits(it, header) }
    }

    /** `permits A, B`: from the keyword to the last token before the class body. */
    private fun reportPermits(keyword: SyntaxToken, header: List<SyntaxToken>) {
        val last = header.last()
        sink(GroovySyntaxFeatures.PERMITS, lines.range(keyword.start, maxOf(keyword.end, last.end)))
    }

    /** The tokens from [first] up to, not including, the `{` of the class body; braces in parentheses are skipped. */
    private fun headerTokens(first: Int): List<SyntaxToken> {
        var depth = 0
        var end = first
        while (end < tokens.size) {
            val type = tokens[end].type
            if (type == GroovyLexer.LBRACE && depth == 0) break
            if (type == GroovyLexer.LPAREN) depth++
            if (type == GroovyLexer.RPAREN) depth--
            end++
        }
        return tokens.subList(first, end)
    }

    /** The token that closes the bracket at [open], or `null` when the source ends first. */
    private fun matchingClose(open: Int): SyntaxToken? {
        var depth = 0
        for (j in open until tokens.size) {
            val type = tokens[j].type
            if (type in OPENERS) depth++
            if (type in CLOSERS && --depth == 0) return tokens[j]
        }
        return null
    }

    private fun report(feature: GroovySyntaxFeature, token: SyntaxToken) {
        sink(feature, lines.range(token.start, token.end))
    }

    private companion object {
        const val RECORD_ANNOTATION = "groovy.transform.RecordType"
        const val SEALED_ANNOTATION = "groovy.transform.Sealed"
        const val NON_SEALED_ANNOTATION = "groovy.transform.NonSealed"

        val NAMES = setOf(GroovyLexer.Identifier, GroovyLexer.CapitalizedIdentifier)
        val OPENERS = setOf(GroovyLexer.LPAREN, GroovyLexer.LBRACK, GroovyLexer.LBRACE)
        val CLOSERS = setOf(GroovyLexer.RPAREN, GroovyLexer.RBRACK, GroovyLexer.RBRACE)

        /**
         * Tokens after which a `switch` starts a statement. `->` is included because a closure body, the commonest
         * place for an old-style switch, starts right after it; a switch expression there is not reported.
         */
        val LINE_CONTINUATIONS = setOf(
            GroovyLexer.ASSIGN,
            GroovyLexer.COMMA,
            GroovyLexer.LPAREN,
            GroovyLexer.LBRACK,
            GroovyLexer.QUESTION,
        )

        val STATEMENT_BOUNDARIES = setOf(
            GroovyLexer.SEMI,
            GroovyLexer.LBRACE,
            GroovyLexer.RBRACE,
            GroovyLexer.RPAREN,
            GroovyLexer.ELSE,
            GroovyLexer.COLON,
            GroovyLexer.DO,
            GroovyLexer.TRY,
            GroovyLexer.FINALLY,
            GroovyLexer.ARROW,
        )
    }
}
