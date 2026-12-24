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
 * - `var x`, a `try (` resource list and `switch` arrows leave nothing in the AST that tells them from `def x`, a
 *   plain `try` and a closure arrow.
 * - `record`, `sealed`, `non-sealed`, `permits` and an interface's `default` methods are contextual keywords or
 *   modifiers, so a token alone cannot tell them from names; they count only inside the header or body of a class
 *   the AST shows is a record, sealed or an interface with default methods.
 * - Every keyword scanned from the token stream is skipped when it is used as a name: after a member access (`.`,
 *   `?.`, `*.`, `.@`, `.&`, `::`) or before a `:` (a map key or named argument).
 */
internal class TokenSyntaxScan(
    private val tokens: List<SyntaxToken>,
    private val lines: SourceLines,
    private val sink: (GroovySyntaxFeature, SourceRange) -> Unit,
) {
    private val starts: IntArray = IntArray(tokens.size) { tokens[it].start }

    fun scanTokens() {
        tokens.indices.forEach { i ->
            if (isUsedAsName(i)) return@forEach
            when (tokens[i].type) {
                GroovyLexer.VAR -> scanVar(i)
                GroovyLexer.TRY -> scanTryResources(i)
                GroovyLexer.DEFAULT -> scanDefaultArrow(i)
                GroovyLexer.CASE -> scanCaseArrow(i)
                GroovyLexer.SWITCH -> scanSwitchExpression(i)
            }
        }
    }

    fun scanClassHeaders(module: ModuleNode) {
        module.classes.forEach(::scanClassHeader)
    }

    /** A keyword after a member access, or followed by `:`, is a property, method or key name, not syntax. */
    private fun isUsedAsName(i: Int): Boolean =
        tokens.getOrNull(i - 1)?.type in MEMBER_ACCESS || tokens.getOrNull(i + 1)?.type == GroovyLexer.COLON

    /**
     * `var x`: `var` at the start of a declaration, followed on the same line by a name. `def var = 1`, `var.size()`,
     * `int t = var` and `println var` followed by a line break use `var` as an ordinary name.
     */
    private fun scanVar(i: Int) {
        if (tokens.getOrNull(i + 1)?.let { !it.newlineBefore && it.type in NAMES } != true) return
        val previous = tokens.getOrNull(i - 1)
        val startsDeclaration = previous == null || tokens[i].newlineBefore ||
            previous.type in DECLARATION_PREFIXES || endsAnnotation(i - 1) || endsLabel(i - 1)
        if (startsDeclaration) report(GroovySyntaxFeatures.VAR_DECLARATION, tokens[i])
    }

    /** Whether the name ending at [i] is an annotation without arguments: `@Deprecated` or `@a.b.C`. */
    private fun endsAnnotation(i: Int): Boolean {
        var j = i
        while (tokens.getOrNull(j)?.type in NAMES) {
            val before = tokens.getOrNull(j - 1)?.type
            if (before == GroovyLexer.AT) return true
            if (before != GroovyLexer.DOT) return false
            j -= 2
        }
        return false
    }

    /** Whether the `:` at [i] ends a statement label: a name at the start of a statement, then `:`. */
    private fun endsLabel(i: Int): Boolean {
        if (tokens.getOrNull(i)?.type != GroovyLexer.COLON || tokens.getOrNull(i - 1)?.type !in NAMES) return false
        val label = tokens[i - 1]
        val before = tokens.getOrNull(i - 2)?.type
        return label.newlineBefore || before == null || before in LABEL_PREFIXES
    }

    /** `try (` opens a resource list; the finding covers the parenthesised list. */
    private fun scanTryResources(i: Int) {
        val open = tokens.getOrNull(i + 1)?.takeIf { it.type == GroovyLexer.LPAREN } ?: return
        val close = matchingClose(i + 1) ?: open
        sink(GroovySyntaxFeatures.TRY_WITH_RESOURCES, lines.range(open.start, close.end))
    }

    /** `default ->` is the arrow of the default label. */
    private fun scanDefaultArrow(i: Int) {
        val next = tokens.getOrNull(i + 1) ?: return
        if (next.type == GroovyLexer.ARROW) report(GroovySyntaxFeatures.SWITCH_ARROW, next)
    }

    /**
     * `case x ->`: the first `->` at the label's own nesting level, before any `:`. A label holds no `;`, so the scan
     * also ends there; it never reads far past its own label.
     */
    private fun scanCaseArrow(i: Int) {
        arrowOfLabel(i)?.let { report(GroovySyntaxFeatures.SWITCH_ARROW, tokens[it]) }
    }

    private fun arrowOfLabel(caseIndex: Int): Int? {
        var depth = 0
        var pendingTernaries = 0
        var found: Int? = null
        var j = caseIndex + 1
        var open = true
        while (open && j < tokens.size) {
            val type = tokens[j].type
            when {
                type in OPENERS -> depth++
                type in CLOSERS -> if (--depth < 0) open = false
                depth > 0 -> Unit
                type == GroovyLexer.SEMI -> open = false
                type == GroovyLexer.QUESTION -> pendingTernaries++
                type == GroovyLexer.COLON -> if (pendingTernaries-- == 0) open = false
                type == GroovyLexer.ARROW -> {
                    found = j
                    open = false
                }
            }
            j++
        }
        return found
    }

    /**
     * A `switch` that does not start a statement is a value. After a line break it starts a statement unless the line
     * before cannot end one (it ends in `=`, `,`, `(`, `[` or `?`); the arrow form is reported separately.
     */
    private fun scanSwitchExpression(i: Int) {
        val previous = tokens.getOrNull(i - 1)?.type ?: return
        val continuesLine = !tokens[i].newlineBefore || previous in LINE_CONTINUATIONS
        if (previous !in STATEMENT_BOUNDARIES && continuesLine) {
            report(GroovySyntaxFeatures.SWITCH_EXPRESSION, tokens[i])
        }
    }

    private fun scanClassHeader(node: ClassNode) {
        val start = lines.offsetOfGroovy(node.lineNumber, node.columnNumber) ?: return
        val annotations = node.annotations.map { it.classNode.name }.toSet()
        val isRecord = node.isRecord || RECORD_ANNOTATION in annotations
        val isSealed = SEALED_ANNOTATION in annotations
        val isNonSealed = NON_SEALED_ANNOTATION in annotations
        val mayHaveDefaults = TRAIT_ANNOTATION in annotations
        if (listOf(isRecord, isSealed, isNonSealed, mayHaveDefaults).none { it }) return

        val first = firstTokenAtOrAfter(start) ?: return
        val bodyStart = bodyStart(first)
        val header = tokens.subList(first, bodyStart)
        // Groovy turns an interface with default methods into a trait; only the `interface` keyword tells them apart.
        if (mayHaveDefaults && header.any { it.type == GroovyLexer.INTERFACE }) scanInterfaceDefaults(bodyStart)
        header.firstOrNull { it.type == GroovyLexer.RECORD }
            ?.takeIf { isRecord }?.let { report(GroovySyntaxFeatures.RECORD, it) }
        header.firstOrNull { it.type == GroovyLexer.SEALED }
            ?.takeIf { isSealed }?.let { report(GroovySyntaxFeatures.SEALED, it) }
        header.firstOrNull { it.type == GroovyLexer.NON_SEALED }
            ?.takeIf { isNonSealed }?.let { report(GroovySyntaxFeatures.NON_SEALED, it) }
        header.firstOrNull { it.type == GroovyLexer.PERMITS }
            ?.takeIf { isSealed }?.let { reportPermits(it, header) }
    }

    /** `default` as a modifier of a member directly in the interface body: not a label, not an annotation default. */
    private fun scanInterfaceDefaults(bodyStart: Int) {
        var depth = 0
        for (j in bodyStart until tokens.size) {
            val type = tokens[j].type
            when {
                type in OPENERS -> depth++
                type in CLOSERS -> if (--depth <= 0) return
                type == GroovyLexer.DEFAULT && depth == 1 && !isUsedAsName(j) && isMemberModifier(j) ->
                    report(GroovySyntaxFeatures.INTERFACE_DEFAULT_METHOD, tokens[j])
            }
        }
    }

    /** Only traits are scanned, so no annotation member's `default` reaches here; a switch label's arrow does not. */
    private fun isMemberModifier(i: Int): Boolean = tokens.getOrNull(i + 1)?.type != GroovyLexer.ARROW

    /** `permits A, B`: from the keyword to the last token before the class body. */
    private fun reportPermits(keyword: SyntaxToken, header: List<SyntaxToken>) {
        val last = header.last()
        sink(GroovySyntaxFeatures.PERMITS, lines.range(keyword.start, maxOf(keyword.end, last.end)))
    }

    /** The index of the first token that starts at or after [offset], by binary search; `null` when none does. */
    private fun firstTokenAtOrAfter(offset: Int): Int? {
        val found = starts.binarySearch(offset)
        val index = if (found >= 0) found else -found - 1
        return index.takeIf { it < tokens.size }
    }

    /** The index of the `{` of the class body (or the end); braces inside parentheses are skipped. */
    private fun bodyStart(first: Int): Int {
        var depth = 0
        var end = first
        while (end < tokens.size) {
            val type = tokens[end].type
            if (type == GroovyLexer.LBRACE && depth == 0) break
            if (type == GroovyLexer.LPAREN) depth++
            if (type == GroovyLexer.RPAREN) depth--
            end++
        }
        return end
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
        const val TRAIT_ANNOTATION = "groovy.transform.Trait"

        val NAMES = setOf(GroovyLexer.Identifier, GroovyLexer.CapitalizedIdentifier)
        val OPENERS = setOf(GroovyLexer.LPAREN, GroovyLexer.LBRACK, GroovyLexer.LBRACE)
        val CLOSERS = setOf(GroovyLexer.RPAREN, GroovyLexer.RBRACK, GroovyLexer.RBRACE)

        val MEMBER_ACCESS = setOf(
            GroovyLexer.DOT,
            GroovyLexer.SAFE_DOT,
            GroovyLexer.SAFE_CHAIN_DOT,
            GroovyLexer.SPREAD_DOT,
            GroovyLexer.METHOD_POINTER,
            GroovyLexer.METHOD_REFERENCE,
            GroovyLexer.AT,
        )

        /** Tokens that can come right before the `var` of a declaration on the same line. */
        val DECLARATION_PREFIXES = setOf(
            GroovyLexer.SEMI,
            GroovyLexer.LBRACE,
            GroovyLexer.RBRACE,
            GroovyLexer.LPAREN,
            GroovyLexer.RPAREN,
            GroovyLexer.COMMA,
            GroovyLexer.FINAL,
            GroovyLexer.ELSE,
        )

        val LABEL_PREFIXES = setOf(GroovyLexer.SEMI, GroovyLexer.LBRACE, GroovyLexer.RBRACE, GroovyLexer.ELSE)

        val LINE_CONTINUATIONS = setOf(
            GroovyLexer.ASSIGN,
            GroovyLexer.COMMA,
            GroovyLexer.LPAREN,
            GroovyLexer.LBRACK,
            GroovyLexer.QUESTION,
        )

        /**
         * Tokens after which a `switch` starts a statement. `->` is included because a closure body, the commonest
         * place for an old-style switch, starts right after it; a switch expression there is not reported.
         */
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
