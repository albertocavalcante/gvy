// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.gvy.source.Utf16LineIndex

/**
 * Token-aware locator for `UnnecessaryPublicModifier` and `UnnecessaryDef*` violations.
 *
 * Skips matches inside strings, comments, member accesses (`obj.public`), map keys (`public:`), and
 * necessary `def` declarations (such as a method's `def run()` on the same line as `def String x`).
 */
object ModifierRangeCalculator {
    private const val PUBLIC_KEYWORD = "public"
    private const val DEF_KEYWORD = "def"
    internal const val METHOD_DEF_RULE = "UnnecessaryDefInMethodDeclaration"

    internal fun calculatePublicModifierRange(
        sourceLine: String,
        message: String,
        tokens: LineTokenView,
    ): Pair<Int, Int> {
        val index = ModifierLineScanner(ModifierSyntaxCursor(sourceLine, tokens)).findPublicModifier(message)
        return if (index >= 0) Pair(index, index + PUBLIC_KEYWORD.length) else calculateDefaultRange(sourceLine)
    }

    internal fun calculateUnnecessaryDefRange(
        ruleName: String,
        sourceLine: String,
        message: String,
        tokens: LineTokenView,
    ): Pair<Int, Int> {
        val index = ModifierLineScanner(ModifierSyntaxCursor(sourceLine, tokens)).findUnnecessaryDef(ruleName, message)
        return if (index >= 0) Pair(index, index + DEF_KEYWORD.length) else calculateDefaultRange(sourceLine)
    }

    /** True when [column] on 0-based [line] of [source] is a Groovy `public` modifier in code. */
    fun isValidPublicModifierAt(source: String, line: Int, column: Int): Boolean {
        val cursor = cursorFor(source, line) ?: return false
        return ModifierLineScanner(cursor).isValidPublicModifierAt(column)
    }

    /** True when [column] on 0-based [line] of [source] is an unnecessary `def` keyword for [ruleName]. */
    fun isUnnecessaryDefAt(source: String, line: Int, column: Int, ruleName: String, message: String = ""): Boolean {
        val cursor = cursorFor(source, line) ?: return false
        return ModifierLineScanner(cursor).isUnnecessaryDefAt(column, ruleName, message)
    }

    private fun cursorFor(source: String, line: Int): ModifierSyntaxCursor? {
        val lines = Utf16LineIndex(source)
        val length = lines.lineLength(line) ?: return null
        val start = lines.lineStart(line)
        val sourceLine = source.substring(start, start + length)
        return ModifierSyntaxCursor(sourceLine, LineTokenView(GroovyTokenIndex.build(source), start))
    }
}

private class ModifierLineScanner(private val cursor: ModifierSyntaxCursor) {

    fun findPublicModifier(message: String): Int {
        val candidates = cursor.collectWordMatches(PUBLIC_KEYWORD).filter(::isValidPublicModifierAt)
        if (candidates.size <= 1) return candidates.firstOrNull() ?: -1

        val refined = when {
            message.contains("class", ignoreCase = true) -> candidates.filter(::isClassPublicModifier)
            message.contains("method", ignoreCase = true) || message.contains("constructor", ignoreCase = true) ->
                candidates.filter { !isClassPublicModifier(it) && isMethodDeclarationAfter(it + PUBLIC_KEYWORD.length) }
            else -> candidates
        }
        return (refined.ifEmpty { candidates }).first()
    }

    fun isValidPublicModifierAt(start: Int): Boolean {
        if (!cursor.isCodeWordAt(start, PUBLIC_KEYWORD) || cursor.hasMemberAccessBefore(start)) return false
        val ch = nextCodeChar(start + PUBLIC_KEYWORD.length)
        return ch != null && isDeclarationFollower(ch) && ch != ':'
    }

    fun findUnnecessaryDef(ruleName: String, message: String): Int =
        cursor.collectWordMatches(DEF_KEYWORD).firstOrNull { isUnnecessaryDefAt(it, ruleName, message) } ?: -1

    fun isUnnecessaryDefAt(start: Int, ruleName: String, message: String): Boolean {
        if (!cursor.isCodeWordAt(start, DEF_KEYWORD) || cursor.hasMemberAccessBefore(start)) return false
        val after = cursor.skipSpaceAndComments(start + DEF_KEYWORD.length)
        val follower = cursor.codeCharAt(after)
        val isMethodRule = ruleName == ModifierRangeCalculator.METHOD_DEF_RULE
        val invalidShape = follower == null ||
            follower in DISALLOWED_DEF_FOLLOWERS ||
            isMethodRule != isMethodDeclarationAfter(after)
        if (invalidShape) return false

        return when {
            hasModifierBefore(start) -> true
            cursor.readWord(after)?.first in MODIFIERS -> true
            isMethodRule -> isUnnecessaryMethodDef(after, message)
            else -> isTypedVariableOrTupleAfter(after)
        }
    }

    private fun isUnnecessaryMethodDef(after: Int, message: String): Boolean {
        val pos = cursor.skipAnnotationsAndModifiers(after)
        val ch = cursor.codeCharAt(pos) ?: return false
        if (ch == '<' || message.contains("constructor", ignoreCase = true)) return true
        val typeEnd = cursor.skipType(pos)
        val nameWord = if (typeEnd >= 0) cursor.readWord(typeEnd) else null
        return nameWord != null &&
            nameWord.first !in NON_DECLARATION_NAMES &&
            nextCodeChar(nameWord.second) == '('
    }

    private fun isTypedVariableOrTupleAfter(after: Int): Boolean {
        val pos = cursor.skipAnnotationsAndModifiers(after)
        val ch = cursor.codeCharAt(pos) ?: return false
        if (ch == '(') return isTypedTupleDeclaration(pos)
        val typeEnd = cursor.skipType(pos)
        val nameWord = if (typeEnd >= 0) cursor.readWord(typeEnd) else null
        return nameWord != null &&
            nameWord.first !in NON_DECLARATION_NAMES &&
            nextCodeChar(nameWord.second) != '('
    }

    private fun isTypedTupleDeclaration(openParen: Int): Boolean {
        val inside = cursor.skipAnnotationsAndModifiers(openParen + 1)
        val typeEnd = cursor.skipType(inside)
        val nameWord = if (typeEnd >= 0) cursor.readWord(typeEnd) else null
        return nameWord != null && nameWord.first !in NON_DECLARATION_NAMES
    }

    private fun isClassPublicModifier(start: Int): Boolean {
        val pos = cursor.skipAnnotationsAndModifiers(start + PUBLIC_KEYWORD.length)
        return cursor.readWord(pos)?.first in TYPE_DECLARATION_KEYWORDS
    }

    private fun isMethodDeclarationAfter(from: Int): Boolean {
        var pos = cursor.skipAnnotationsAndModifiers(from)
        if (cursor.codeCharAt(pos) == '<') {
            pos = cursor.skipBalanced(pos, '<', '>')
        }
        val firstWord = if (pos >= 0) cursor.readWord(pos) else null
        val isTypeDecl = firstWord == null || firstWord.first in TYPE_DECLARATION_KEYWORDS
        return when {
            isTypeDecl -> false
            nextCodeChar(firstWord.second) == '(' -> true
            else -> hasTypedMethodSignature(pos)
        }
    }

    private fun hasTypedMethodSignature(pos: Int): Boolean {
        val typeEnd = cursor.skipType(pos)
        val methodName = if (typeEnd >= 0) cursor.readWord(typeEnd) else null
        return methodName != null &&
            methodName.first !in NON_DECLARATION_NAMES &&
            nextCodeChar(methodName.second) == '('
    }

    private fun hasModifierBefore(start: Int): Boolean {
        val index = skipPrecedingAnnotations(cursor.prevCodeCharIndex(start))
        val wordStart = if (index >= 0 && cursor.isWordCharAt(index)) cursor.wordStartOf(index) else -1
        if (wordStart < 0) return false
        val word = cursor.line.substring(wordStart, index + 1)
        val beforeWord = cursor.prevCodeCharIndex(wordStart)
        return word in MODIFIERS || (cursor.codeCharAt(beforeWord) == '@' && hasModifierBefore(beforeWord))
    }

    private fun skipPrecedingAnnotations(from: Int): Int {
        var index = from
        while (index >= 0 && cursor.codeCharAt(index) == ')') {
            val open = cursor.findMatchingOpenParen(index)
            val beforeAnnotation = if (open >= 0) {
                cursor.skipBackwardAnnotationName(cursor.prevCodeCharIndex(open))
            } else {
                -1
            }
            if (beforeAnnotation < 0 || beforeAnnotation == index) return -1
            index = beforeAnnotation
        }
        return index
    }

    private fun nextCodeChar(from: Int): Char? = cursor.codeCharAt(cursor.skipSpaceAndComments(from))

    private fun isDeclarationFollower(ch: Char): Boolean = ch == '@' || ch == '<' || Character.isJavaIdentifierStart(ch)

    private companion object {
        private const val PUBLIC_KEYWORD = "public"
        private const val DEF_KEYWORD = "def"
        private const val DISALLOWED_DEF_FOLLOWERS = ":=.;,)]}"
        private val MODIFIERS = setOf(
            "public",
            "private",
            "protected",
            "static",
            "final",
            "abstract",
            "synchronized",
            "volatile",
            "transient",
            "native",
            "strictfp",
            "default",
        )
        private val TYPE_DECLARATION_KEYWORDS = setOf("class", "interface", "enum", "trait")
        private val NON_DECLARATION_NAMES = setOf(
            "class",
            "interface",
            "enum",
            "trait",
            "return",
            "if",
            "else",
            "for",
            "while",
            "switch",
            "case",
            "default",
            "try",
            "catch",
            "finally",
            "throw",
            "throws",
            "new",
            "do",
            "assert",
            "break",
            "continue",
            "import",
            "package",
            "def",
            "in",
            "as",
            "instanceof",
            "extends",
            "implements",
            "void",
        )
    }
}

private class ModifierSyntaxCursor(val line: String, private val tokens: LineTokenView) {

    fun codeCharAt(index: Int): Char? = if (index in line.indices && tokens.isCodeAt(index)) line[index] else null

    fun isWordCharAt(index: Int): Boolean = index in line.indices && Character.isJavaIdentifierPart(line[index])

    fun collectWordMatches(word: String): List<Int> {
        val matches = mutableListOf<Int>()
        var searchFrom = 0
        while (searchFrom <= line.length - word.length) {
            val idx = line.indexOf(word, startIndex = searchFrom)
            if (idx < 0) break
            if (isCodeWordAt(idx, word)) {
                matches += idx
            }
            searchFrom = idx + 1
        }
        return matches
    }

    fun isCodeWordAt(start: Int, word: String): Boolean {
        val end = start + word.length
        if (start < 0 || end > line.length || !line.regionMatches(start, word, 0, word.length)) return false
        return !isWordCharAt(start - 1) && !isWordCharAt(end) && tokens.isCodeAt(start)
    }

    fun hasMemberAccessBefore(start: Int): Boolean {
        val prev = prevCodeCharIndex(start)
        if (prev < 0) return false
        return line[prev] == '.' ||
            (prev > 0 && line.substring(prev - 1, prev + 1) in MEMBER_OPERATORS)
    }

    fun skipBackwardAnnotationName(endIndex: Int): Int {
        var cursor = endIndex
        while (isAnnotationPathChar(codeCharAt(cursor))) {
            cursor--
        }
        return if (codeCharAt(cursor) == '@') prevCodeCharIndex(cursor) else endIndex
    }

    fun skipAnnotationsAndModifiers(from: Int): Int {
        var pos = skipSpaceAndComments(from)
        var advanced = true
        while (advanced && codeCharAt(pos) != null) {
            val next = if (line[pos] == '@') {
                skipAnnotation(pos)
            } else {
                readWord(pos)?.takeIf { it.first in MODIFIERS }?.second ?: -1
            }
            if (next > pos) {
                pos = skipSpaceAndComments(next)
            } else {
                advanced = false
            }
        }
        return pos
    }

    fun skipType(from: Int): Int {
        val first = readWord(from) ?: return -1
        if (first.first in NON_TYPE_KEYWORDS) return -1
        var pos = skipQualifiedSegments(first.second)
        if (pos < 0) return -1
        val afterName = skipSpaceAndComments(pos)
        if (codeCharAt(afterName) == '<') {
            pos = skipBalanced(afterName, '<', '>')
            if (pos < 0) return -1
        }
        return skipArrayBrackets(pos)
    }

    fun skipBalanced(openPos: Int, openChar: Char, closeChar: Char): Int {
        var depth = 0
        for (i in openPos until line.length) {
            val ch = codeCharAt(i)
            depth += when (ch) {
                openChar -> 1
                closeChar -> -1
                else -> 0
            }
            if (ch == closeChar && depth == 0) return i + 1
        }
        return -1
    }

    fun findMatchingOpenParen(closePos: Int): Int {
        var depth = 0
        for (i in closePos downTo 0) {
            val ch = codeCharAt(i)
            depth += when (ch) {
                ')' -> 1
                '(' -> -1
                else -> 0
            }
            if (ch == '(' && depth == 0) return i
        }
        return -1
    }

    fun readWord(from: Int): Pair<String, Int>? {
        val start = skipSpaceAndComments(from)
        val firstChar = codeCharAt(start) ?: return null
        if (!Character.isJavaIdentifierStart(firstChar)) return null
        var end = start + 1
        while (end < line.length && tokens.isCodeAt(end) && Character.isJavaIdentifierPart(line[end])) {
            end++
        }
        return line.substring(start, end) to end
    }

    fun skipSpaceAndComments(from: Int): Int {
        var i = from
        while (i < line.length && (line[i].isWhitespace() || tokens.isInComment(i))) {
            i++
        }
        return i
    }

    fun prevCodeCharIndex(before: Int): Int {
        var i = before - 1
        while (i >= 0 && (line[i].isWhitespace() || tokens.isInComment(i))) {
            i--
        }
        return if (i >= 0 && tokens.isCodeAt(i)) i else -1
    }

    fun wordStartOf(endCharIndex: Int): Int {
        var i = endCharIndex
        while (i > 0 && tokens.isCodeAt(i - 1) && isWordCharAt(i - 1)) {
            i--
        }
        return i
    }

    private fun skipAnnotation(atIndex: Int): Int {
        var pos = skipSpaceAndComments(atIndex + 1)
        while (isAnnotationPathChar(codeCharAt(pos))) {
            pos++
        }
        val afterName = skipSpaceAndComments(pos)
        if (codeCharAt(afterName) == '(') {
            val close = tokens.findMatchingCloseParen(line, afterName)
            return if (close >= 0) close + 1 else line.length
        }
        return pos
    }

    private fun skipQualifiedSegments(from: Int): Int {
        var pos = from
        var readingQualified = true
        while (readingQualified) {
            val dotPos = skipSpaceAndComments(pos)
            if (codeCharAt(dotPos) == '.') {
                val segment = readWord(dotPos + 1) ?: return -1
                pos = segment.second
            } else {
                readingQualified = false
            }
        }
        return pos
    }

    private fun skipArrayBrackets(from: Int): Int {
        var pos = from
        var readingBrackets = true
        while (readingBrackets) {
            val open = skipSpaceAndComments(pos)
            val close = if (codeCharAt(open) == '[') skipSpaceAndComments(open + 1) else -1
            if (codeCharAt(close) == ']') {
                pos = close + 1
            } else {
                readingBrackets = false
            }
        }
        return pos
    }

    private companion object {
        private val MEMBER_OPERATORS = setOf(".@", ".&", "::")
        private val MODIFIERS = setOf(
            "public",
            "private",
            "protected",
            "static",
            "final",
            "abstract",
            "synchronized",
            "volatile",
            "transient",
            "native",
            "strictfp",
            "default",
        )
        private val NON_TYPE_KEYWORDS = setOf(
            "class",
            "interface",
            "enum",
            "trait",
            "return",
            "if",
            "else",
            "for",
            "while",
            "switch",
            "case",
            "default",
            "try",
            "catch",
            "finally",
            "throw",
            "throws",
            "new",
            "do",
            "assert",
            "break",
            "continue",
            "import",
            "package",
            "def",
            "in",
            "as",
            "instanceof",
            "extends",
            "implements",
        )
    }
}

private fun isAnnotationPathChar(ch: Char?): Boolean = ch != null && (Character.isJavaIdentifierPart(ch) || ch == '.')
