// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.internal

import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex.DiagnosticToken
import com.github.albertocavalcante.groovyparser.tokens.TokenContext
import com.github.albertocavalcante.nativeapi.ParserDiagnostic
import com.github.albertocavalcante.nativeapi.ParserSeverity
import groovyjarjarantlr4.v4.runtime.Token
import org.codehaus.groovy.syntax.SyntaxException

private const val SCRIPT_BODY_MARKER = "a class generated from the script body based on the file name"
private val DUPLICATE_CLASS_PREFIX = Regex("^Invalid duplicate class definition of class (\\S+) :")
private val TYPE_DECLARATION_KEYWORDS = setOf("CLASS", "INTERFACE", "ENUM", "TRAIT", "RECORD")
private val PROPERTY_OPERATORS = setOf(
    "DOT",
    "SAFE_DOT",
    "SAFE_CHAIN_DOT",
    "SPREAD_DOT",
    "METHOD_POINTER",
    "METHOD_REFERENCE",
)

/**
 * Refines Groovy's script-body duplicate class error by narrowing its range from the whole
 * declaration down to the declared type's name identifier, with a dedicated code and no file path.
 */
internal fun scriptClassClashDiagnostic(
    error: SyntaxException,
    source: SourceSnapshot,
    index: GroovyTokenIndex,
): ParserDiagnostic? {
    val original = error.originalMessage ?: return null
    if (!index.complete || SCRIPT_BODY_MARKER !in original) return null
    val className = DUPLICATE_CLASS_PREFIX.find(original)?.groupValues?.get(1) ?: return null
    val startOffset = source.compilerOffsetOrNull(error.line, error.startColumn) ?: return null
    val endOffset = source.compilerOffsetOrNull(error.endLine, error.endColumn)
        ?: source.compilerOffset(error.endLine, error.endColumn)
    if (endOffset <= startOffset) return null

    val simpleName = className.substringAfterLast('.')
    val nameToken = findDeclaredTypeName(index.diagnosticTokens, source.text, startOffset, endOffset, simpleName)
        ?: return null
    return ParserDiagnostic(
        range = source.range(nameToken.start, nameToken.end),
        severity = ParserSeverity.ERROR,
        message = "Duplicate class '$className': script code in this file also generates a class named after the file.",
        source = "groovy-parser",
        code = "duplicate-class",
    )
}

private fun findDeclaredTypeName(
    tokens: List<DiagnosticToken>,
    text: String,
    startOffset: Int,
    endOffset: Int,
    simpleName: String,
): DiagnosticToken? {
    val headerTokens = tokens.asSequence()
        .dropWhile { it.start < startOffset }
        .takeWhile { it.start < endOffset }
        .filter(::isHeaderCodeToken)

    var parenDepth = 0
    var bracketDepth = 0
    var awaitingName = false
    var previousSymbol = ""

    for (token in headerTokens) {
        val symbol = token.symbolicName
        val atHeaderLevel = parenDepth == 0 && bracketDepth == 0
        if (atHeaderLevel && symbol == "LBRACE") return null
        if (atHeaderLevel && awaitingName && matchesName(text, token, endOffset, simpleName)) return token
        if (atHeaderLevel) {
            awaitingName = startsTypeDeclaration(symbol, previousSymbol)
            previousSymbol = symbol
        }
        parenDepth = updateDepth(parenDepth, symbol, "LPAREN", "RPAREN")
        bracketDepth = updateDepth(bracketDepth, symbol, "LBRACK", "RBRACK")
    }
    return null
}

private fun startsTypeDeclaration(symbol: String, previousSymbol: String): Boolean =
    symbol in TYPE_DECLARATION_KEYWORDS && previousSymbol !in PROPERTY_OPERATORS

private fun isHeaderCodeToken(token: DiagnosticToken): Boolean =
    token.channel == Token.DEFAULT_CHANNEL && token.context == TokenContext.Code && token.symbolicName != "NL"

private fun matchesName(text: String, token: DiagnosticToken, endOffset: Int, simpleName: String): Boolean =
    token.end <= endOffset &&
        token.end - token.start == simpleName.length &&
        text.regionMatches(token.start, simpleName, 0, simpleName.length)

private fun updateDepth(depth: Int, symbol: String, open: String, close: String): Int = when (symbol) {
    open -> depth + 1
    close -> maxOf(0, depth - 1)
    else -> depth
}
