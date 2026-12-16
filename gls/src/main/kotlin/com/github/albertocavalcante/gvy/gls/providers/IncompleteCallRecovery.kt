// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers

import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import org.eclipse.lsp4j.Position

/**
 * Creates a parse-only copy for a method call that is still open at the caret, where the caret is at the start of
 * an argument (directly after the `(` or after a `,` of that call): a placeholder argument is inserted there, the
 * call is closed unless a `)` is the next thing after the caret (on this line or a later one),
 * and closers still missing are appended on a last line of their own. There is no copy when the caret's line holds
 * code after it, or when the delimiters of the whole buffer do not balance once the call is closed.
 *
 * The copy can parse as something other than a call (`1 in (null)`), so the caller checks that the placeholder is an
 * argument of the call it resolves.
 */
internal object IncompleteCallRecovery {
    private const val PLACEHOLDER = "null"
    private val notCalls = setOf("if", "while", "for", "switch", "catch", "synchronized", "return", "assert", "throw")
    private val incompleteCallSuffix = Regex("([\\p{L}_$][\\p{L}\\p{N}_$]*)[ \\t]*\\([ \\t]*$")

    /** The parse-only [source] and the index of the argument the placeholder stands for. */
    data class RepairedCall(val source: String, val argumentIndex: Int)

    private data class CallAtCaret(
        val offset: Int,
        val methodStart: Int,
        val openParen: Int,
        val argumentIndex: Int,
        val hasCallCloserAfterCursor: Boolean,
    )

    fun repair(source: String, position: Position, tokenIndex: GroovyTokenIndex?): RepairedCall? {
        val offset = offsetAt(source, position) ?: return null
        val tokens = tokenIndex ?: GroovyTokenIndex.build(source)
        val call = findCallAtCaret(source, offset, tokens)?.takeIf { hasSafeCallTokens(it, tokens) }
        val closers = call?.let { missingClosers(source, it, tokens) }
        return closers?.let { RepairedCall(insertPlaceholder(source, call, it), call.argumentIndex) }
    }

    private fun findCallAtCaret(source: String, offset: Int, tokens: GroovyTokenIndex): CallAtCaret? {
        val caret = OpenCallCaret.at(source, offset, tokens) ?: return null
        val methodStart = methodStart(source.substring(0, caret.openParen + 1), source)
        val hasCallCloser = callCloserAfterCaret(source.substring(offset))
        return if (methodStart == null || hasCallCloser == null) {
            null
        } else {
            CallAtCaret(offset, methodStart, caret.openParen, caret.argumentIndex, hasCallCloser)
        }
    }

    private fun offsetAt(source: String, position: Position): Int? {
        val index = TextIndex(source)
        return position.takeIf { index.isValidPosition(it) }?.let { index.offsetOf(it) }
    }

    private fun methodStart(prefix: String, source: String): Int? {
        val name = incompleteCallSuffix.find(prefix)?.groups?.get(1) ?: return null
        if (name.value in notCalls) return null
        val start = name.range.first
        val hasIdentifierPrefix = start > 0 && Character.isJavaIdentifierPart(source.codePointBefore(start))
        val isConstructor = prefix.substring(0, start).trimEnd().endsWith("new")
        return start.takeUnless { hasIdentifierPrefix || isConstructor }
    }

    /**
     * Whether a `)` is the next thing after the caret, on this line or a later one; it is taken as the call's own.
     * Null when the caret's line continues with code, where a placeholder would join it. Later lines may hold
     * anything: [missingClosers] refuses a rest that does not balance.
     */
    private fun callCloserAfterCaret(afterCaret: String): Boolean? {
        val first = afterCaret.indexOfFirst { !it.isWhitespace() }
        val hasCallCloser = first >= 0 && afterCaret[first] == ')'
        val restOfLine = afterCaret.substringBefore('\n')
        return hasCallCloser.takeIf { restOfLine.all { it.isWhitespace() || it in ")]}" } }
    }

    private fun hasSafeCallTokens(call: CallAtCaret, tokens: GroovyTokenIndex): Boolean {
        if (!tokens.hasCompleteLexicalCoverage) return false
        return tokens.isCodeAt(call.methodStart) && tokens.isCodeAt(call.openParen)
    }

    private fun missingClosers(source: String, call: CallAtCaret, tokens: GroovyTokenIndex): String? {
        val delimiters = ArrayDeque<Char>()
        val validPrefix = scan(source, 0, call.offset, tokens, delimiters)
        val validCall = validPrefix && (call.hasCallCloserAfterCursor || closeDelimiter(')', delimiters))
        val validSuffix = validCall && scan(source, call.offset, source.length, tokens, delimiters)
        return if (validSuffix) delimiters.reversed().joinToString("") { matchingCloser(it).toString() } else null
    }

    private fun scan(
        source: String,
        start: Int,
        end: Int,
        tokens: GroovyTokenIndex,
        delimiters: ArrayDeque<Char>,
    ): Boolean {
        for (offset in start until end) {
            if (!trackDelimiter(source[offset], offset, tokens, delimiters)) return false
        }
        return true
    }

    private fun trackDelimiter(
        character: Char,
        offset: Int,
        tokens: GroovyTokenIndex,
        delimiters: ArrayDeque<Char>,
    ): Boolean {
        if (tokens.isInCommentOrString(offset)) return true
        return when (character) {
            '(', '[', '{' -> delimiters.addLast(character).let { true }
            ')', ']', '}' -> closeDelimiter(character, delimiters)
            else -> true
        }
    }

    private fun closeDelimiter(closer: Char, delimiters: ArrayDeque<Char>): Boolean {
        val expected = when (closer) {
            ')' -> '('
            ']' -> '['
            '}' -> '{'
            else -> return false
        }
        if (delimiters.lastOrNull() != expected) return false
        delimiters.removeLast()
        return true
    }

    private fun matchingCloser(opening: Char): Char = when (opening) {
        '(' -> ')'
        '[' -> ']'
        '{' -> '}'
        else -> error("Unexpected opening delimiter: $opening")
    }

    private fun insertPlaceholder(source: String, call: CallAtCaret, closers: String): String =
        buildString(source.length + PLACEHOLDER.length + closers.length + 2) {
            append(source, 0, call.offset)
            append(PLACEHOLDER)
            if (!call.hasCallCloserAfterCursor) append(')')
            append(source, call.offset, source.length)
            // On a line of their own: the buffer may end in a line comment.
            if (closers.isNotEmpty()) append('\n').append(closers)
        }
}
