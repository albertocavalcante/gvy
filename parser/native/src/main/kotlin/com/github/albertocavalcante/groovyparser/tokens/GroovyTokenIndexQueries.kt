// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.tokens

import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex.DiagnosticToken
import groovyjarjarantlr4.v4.runtime.Token

private const val LBRACE = "LBRACE"
private const val RBRACE = "RBRACE"
private const val LPAREN = "LPAREN"
private const val RPAREN = "RPAREN"
private const val LBRACK = "LBRACK"
private const val RBRACK = "RBRACK"
private const val SAFE_INDEX = "SAFE_INDEX"
private const val COMMA = "COMMA"
private const val QUESTION = "QUESTION"
private const val COLON = "COLON"
private const val SEMI = "SEMI"
private const val NL = "NL"
private const val ELSE = "ELSE"
private const val DO = "DO"
private const val GSTRING_BEGIN = "GStringBegin"
private const val GSTRING_PART = "GStringPart"

private val CONTROL_PAREN_KEYWORDS = setOf("IF", "WHILE", "FOR")
private val MEMBER_ACCESS_OPERATORS = setOf(
    "DOT",
    "SAFE_DOT",
    "SPREAD_DOT",
    "METHOD_POINTER",
    "METHOD_REFERENCE",
    "AT",
)
private val RECEIVER_CHAIN_OPERATORS = setOf("DOT", "SAFE_DOT")
private val RECEIVER_PRIMARY_TOKENS = setOf("Identifier", "CapitalizedIdentifier", "THIS", "SUPER")
private val CHAIN_CONTINUATION_TOKENS = setOf(
    "DOT",
    "SAFE_DOT",
    "SPREAD_DOT",
    "METHOD_POINTER",
    "METHOD_REFERENCE",
)
private val STATEMENT_START_TOKENS = setOf(SEMI, LBRACE, RBRACE, "ARROW", ELSE)
private val CONTINUATION_PREDECESSORS = setOf(
    "ASSIGN",
    "RETURN",
    QUESTION,
    "ELVIS",
    COMMA,
    LPAREN,
    LBRACK,
    SAFE_INDEX,
    "DOT",
    "SAFE_DOT",
    "SPREAD_DOT",
)
private val OPEN_PARENS = setOf(LPAREN)
private val OPEN_BRACKS = setOf(LBRACK, SAFE_INDEX)

/**
 * True when UTF-16 [offset] is the opening `{` of a GString interpolation (`${...}`),
 * immediately following a `GStringBegin` or `GStringPart` token.
 */
fun GroovyTokenIndex.isGStringInterpolationBrace(offset: Int): Boolean {
    val idx = tokenIndexStartingAt(offset, LBRACE)
    if (idx <= 0) return false
    val prev = diagnosticTokens[idx - 1]
    return prev.end == offset && (prev.symbolicName == GSTRING_BEGIN || prev.symbolicName == GSTRING_PART)
}

/**
 * True when the half-open UTF-16 span `[startOffset, endOffset)` overlaps any string or GString token.
 */
fun GroovyTokenIndex.overlapsString(startOffset: Int, endOffset: Int): Boolean {
    if (startOffset >= endOffset || spans.isEmpty()) return false
    val after = -spans.binarySearch { if (it.start <= startOffset) -1 else 1 } - 1
    var index = maxOf(0, after - 1)
    while (index < spans.size && spans[index].start < endOffset) {
        val span = spans[index]
        val isString = span.context is TokenContext.StringLiteral || span.context is TokenContext.GString
        if (isString && span.end > startOffset) return true
        index++
    }
    return false
}

/**
 * True when UTF-16 [offset] is a `;` token serving as the empty-statement body of
 * `if`, `else`, `while`, `for`, or `do`.
 */
fun GroovyTokenIndex.isControlFlowEmptyBodySemicolon(offset: Int): Boolean {
    val semiIdx = if (complete) tokenIndexStartingAt(offset, SEMI) else -1
    val prevIdx = if (semiIdx >= 0) previousTokenIndex(semiIdx, skipNewlines = true) else -1
    if (prevIdx < 0) return false
    return when (diagnosticTokens[prevIdx].symbolicName) {
        ELSE, DO -> !isMemberAccessBefore(prevIdx)
        RPAREN -> isControlParenHeaderEndingAt(prevIdx)
        else -> false
    }
}

/**
 * True when `[callStartOffset, closeParenOffset]` is a standalone single-positional-argument setter call:
 * - balanced single argument with no top-level `,` or named-argument `:`,
 * - not followed by member chaining or expression continuations (including across a line break),
 * - positioned as a standalone statement (not the RHS of an assignment or expression).
 */
fun GroovyTokenIndex.isStandaloneSingleArgSetterCall(
    callStartOffset: Int,
    openParenOffset: Int,
    closeParenOffset: Int,
): Boolean {
    if (!complete) return false
    val callIdx = tokenIndexStartingAt(callStartOffset)
    val openIdx = tokenIndexStartingAt(openParenOffset, LPAREN)
    val closeIdx = tokenIndexStartingAt(closeParenOffset, RPAREN)
    if (callIdx < 0 || openIdx < 0 || closeIdx <= openIdx) return false

    return hasSinglePositionalArgument(openIdx, closeIdx) &&
        hasStatementBoundaryAfter(closeIdx) &&
        hasStatementBoundaryBefore(callIdx)
}

private fun GroovyTokenIndex.tokenIndexStartingAt(offset: Int, expectedSymbolicName: String? = null): Int {
    if (offset < 0 || diagnosticTokens.isEmpty()) return -1
    val after = -diagnosticTokens.binarySearch { if (it.start <= offset) -1 else 1 } - 1
    val idx = after - 1
    val token = diagnosticTokens.getOrNull(idx) ?: return -1
    val matches = token.start == offset &&
        token.channel == Token.DEFAULT_CHANNEL &&
        (expectedSymbolicName == null || token.symbolicName == expectedSymbolicName)
    return if (matches) idx else -1
}

private fun GroovyTokenIndex.previousTokenIndex(fromIdx: Int, skipNewlines: Boolean): Int {
    var idx = fromIdx - 1
    while (idx >= 0) {
        val token = diagnosticTokens[idx]
        if (token.channel == Token.DEFAULT_CHANNEL && (!skipNewlines || token.symbolicName != NL)) return idx
        idx--
    }
    return -1
}

private fun GroovyTokenIndex.nextTokenIndex(fromIdx: Int, skipNewlines: Boolean): Int {
    var idx = fromIdx + 1
    while (idx < diagnosticTokens.size) {
        val token = diagnosticTokens[idx]
        if (token.channel == Token.DEFAULT_CHANNEL && (!skipNewlines || token.symbolicName != NL)) return idx
        idx++
    }
    return -1
}

private fun GroovyTokenIndex.isMemberAccessBefore(idx: Int): Boolean {
    val prevIdx = previousTokenIndex(idx, skipNewlines = true)
    return prevIdx >= 0 && diagnosticTokens[prevIdx].symbolicName in MEMBER_ACCESS_OPERATORS
}

private fun GroovyTokenIndex.findMatchingOpenDelimiter(closeIdx: Int, openNames: Set<String>, closeName: String): Int {
    var depth = 0
    for (idx in closeIdx downTo 0) {
        val token = diagnosticTokens[idx]
        if (token.channel != Token.DEFAULT_CHANNEL) continue
        when (token.symbolicName) {
            closeName -> depth++
            in openNames -> if (--depth == 0) return idx
        }
    }
    return -1
}

private fun GroovyTokenIndex.isControlParenHeaderEndingAt(closeParenIdx: Int): Boolean {
    val openParenIdx = findMatchingOpenDelimiter(closeParenIdx, OPEN_PARENS, RPAREN)
    val kwIdx = if (openParenIdx >= 0) previousTokenIndex(openParenIdx, skipNewlines = true) else -1
    if (kwIdx < 0) return false
    return diagnosticTokens[kwIdx].symbolicName in CONTROL_PAREN_KEYWORDS && !isMemberAccessBefore(kwIdx)
}

private fun GroovyTokenIndex.hasSinglePositionalArgument(openIdx: Int, closeIdx: Int): Boolean {
    val scanner = SetterArgumentScanner()
    for (idx in openIdx..closeIdx) {
        val token = diagnosticTokens[idx]
        if (token.channel == Token.DEFAULT_CHANNEL && !scanner.accept(token, idx == closeIdx)) {
            return false
        }
    }
    return scanner.isBalanced()
}

private fun GroovyTokenIndex.hasStatementBoundaryAfter(closeIdx: Int): Boolean {
    val afterIdx = nextTokenIndex(closeIdx, skipNewlines = false)
    if (afterIdx < 0) return true
    return when (diagnosticTokens[afterIdx].symbolicName) {
        SEMI, RBRACE -> true
        NL -> {
            val nextCodeIdx = nextTokenIndex(afterIdx, skipNewlines = true)
            nextCodeIdx < 0 || diagnosticTokens[nextCodeIdx].symbolicName !in CHAIN_CONTINUATION_TOKENS
        }
        else -> false
    }
}

private fun GroovyTokenIndex.hasStatementBoundaryBefore(callIdx: Int): Boolean {
    val receiverStart = walkReceiverStart(callIdx)
    if (receiverStart < 0) return false
    val beforeIdx = previousTokenIndex(receiverStart, skipNewlines = false)
    if (beforeIdx < 0) return true
    val before = diagnosticTokens[beforeIdx]
    return when (before.symbolicName) {
        in STATEMENT_START_TOKENS -> true
        NL -> {
            val prevCodeIdx = previousTokenIndex(beforeIdx, skipNewlines = true)
            prevCodeIdx < 0 || diagnosticTokens[prevCodeIdx].symbolicName !in CONTINUATION_PREDECESSORS
        }
        RPAREN -> isControlParenHeaderEndingAt(beforeIdx)
        else -> false
    }
}

private fun GroovyTokenIndex.walkReceiverStart(callIdx: Int): Int {
    var current = callIdx
    while (true) {
        val dotIdx = previousTokenIndex(current, skipNewlines = true)
        if (dotIdx < 0 || diagnosticTokens[dotIdx].symbolicName !in RECEIVER_CHAIN_OPERATORS) {
            return current
        }
        val stepped = stepBeforePostfix(previousTokenIndex(dotIdx, skipNewlines = true))
        if (stepped < 0) return -1
        current = stepped
    }
}

private fun GroovyTokenIndex.stepBeforePostfix(endIdx: Int): Int {
    var idx = endIdx
    while (idx >= 0 && diagnosticTokens[idx].symbolicName == RBRACK) {
        val openIdx = findMatchingOpenDelimiter(idx, OPEN_BRACKS, RBRACK)
        idx = if (openIdx >= 0) previousTokenIndex(openIdx, skipNewlines = true) else -1
    }
    if (idx < 0) return -1
    return when (diagnosticTokens[idx].symbolicName) {
        RPAREN -> {
            val openIdx = findMatchingOpenDelimiter(idx, OPEN_PARENS, RPAREN)
            val beforeOpen = if (openIdx >= 0) previousTokenIndex(openIdx, skipNewlines = true) else -1
            if (beforeOpen >= 0 && diagnosticTokens[beforeOpen].symbolicName in RECEIVER_PRIMARY_TOKENS) {
                beforeOpen
            } else {
                openIdx
            }
        }
        in RECEIVER_PRIMARY_TOKENS -> idx
        else -> -1
    }
}

private class SetterArgumentScanner {
    private var parens = 0
    private var brackets = 0
    private var braces = 0
    private var ternaryDepth = 0

    fun accept(token: DiagnosticToken, isFinal: Boolean): Boolean = when (token.symbolicName) {
        LPAREN, RPAREN, LBRACK, SAFE_INDEX, RBRACK, LBRACE, RBRACE -> acceptDelimiter(token.symbolicName, isFinal)
        COMMA -> !isTopLevel()
        QUESTION -> {
            if (isTopLevel()) ternaryDepth++
            true
        }
        COLON -> !isTopLevel() || (--ternaryDepth >= 0)
        else -> true
    }

    fun isBalanced(): Boolean = parens == 0 && brackets == 0 && braces == 0

    private fun isTopLevel(): Boolean = parens == 1 && brackets == 0 && braces == 0

    private fun acceptDelimiter(name: String, isFinal: Boolean): Boolean = when (name) {
        LPAREN -> ++parens > 0
        RPAREN -> {
            parens--
            parens > 0 || (parens == 0 && isFinal)
        }
        LBRACK, SAFE_INDEX -> ++brackets > 0
        RBRACK -> --brackets >= 0
        LBRACE -> ++braces > 0
        else -> --braces >= 0
    }
}
