// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

private val GROOVY_TYPE_DECL_REGEX = Regex("""\b(?:class|@?interface|trait|enum)\s+([A-Za-z_]\w*)\b""")
private val GROOVY_CONTROL_PREFIX = Regex("""^\s*(?:return|throw|assert|if|while|for|switch|catch|else|new)\b""")
private val GROOVY_PARAM_MODIFIERS = setOf("final", "def")
private const val MAX_GROOVY_PARAM_SCAN_LINES = 24
private const val MAX_GROOVY_PARAM_SCAN_CHARS = 2048
private const val TRIPLE_QUOTE_LEN = 3
private const val NEW_KEYWORD = "new"

internal data class GroovyDeclarationMatch(val lineNumber: Int, val columnNumber: Int)

internal data class ScopedGroovyLine(val lineIndex: Int, val text: String, val columnOffset: Int)

internal fun findGroovyClassMatch(
    sourcePath: Path,
    className: String,
    checkCancelled: () -> Unit = {},
): GroovyDeclarationMatch? {
    checkCancelled()
    val content = runCatching { Files.readString(sourcePath, StandardCharsets.UTF_8) }.getOrNull() ?: return null
    return findGroovyClassMatchInContent(content, className, checkCancelled)
}

internal fun findGroovyClassMatchInContent(
    content: String,
    className: String,
    checkCancelled: () -> Unit = {},
): GroovyDeclarationMatch? {
    val targetChain = className.substringAfterLast('.').split('$').filter { it.isNotEmpty() }
    if (targetChain.isEmpty()) return null
    val masked = maskGroovyCommentsAndStringsPreservingColumns(content, checkCancelled)
    val tracker = GroovyScopeTracker(targetChain, checkCancelled)
    masked.forEachIndexed(tracker::processLine)
    return tracker.targetClassDeclaration
}

internal fun findGroovyMethodMatch(
    sourcePath: Path,
    query: JavaCallableQuery,
    checkCancelled: () -> Unit = {},
): GroovyDeclarationMatch? {
    checkCancelled()
    val methodName = query.memberName ?: return null
    val content = runCatching { Files.readString(sourcePath, StandardCharsets.UTF_8) }.getOrNull() ?: return null
    return findGroovyMethodMatchInContent(
        content,
        query.className,
        methodName,
        query.parameterCount,
        query.parameterTypes,
        checkCancelled,
    )
}

@Suppress("LongParameterList")
internal fun findGroovyMethodMatchInContent(
    content: String,
    className: String,
    methodName: String,
    parameterCount: Int?,
    parameterTypes: List<String>?,
    checkCancelled: () -> Unit = {},
): GroovyDeclarationMatch? {
    val masked = maskGroovyCommentsAndStringsPreservingColumns(content, checkCancelled)
    val scopedLines = collectScopedGroovyBodyLines(masked, className, checkCancelled)
    val escapedMethod = Regex.escape(methodName)
    val pattern = Regex(
        """\b(?:def|public|protected|private|static|final|synchronized|abstract|native|strictfp|void|""" +
            """[A-Za-z_][\w.<>\[\]?]*)\s+$escapedMethod\s*\(""",
    )
    val candidates = mutableListOf<GroovyMethodCandidate>()
    for (scoped in scopedLines) {
        checkCancelled()
        for (match in pattern.findAll(scoped.text)) {
            buildGroovyMethodCandidate(masked, scoped, match, checkCancelled)?.let(candidates::add)
        }
    }
    return selectGroovyMethodOverload(candidates, parameterCount, parameterTypes)?.match
}

private fun buildGroovyMethodCandidate(
    masked: List<String>,
    scoped: ScopedGroovyLine,
    match: MatchResult,
    checkCancelled: () -> Unit,
): GroovyMethodCandidate? {
    val prefix = scoped.text.substring(0, match.range.first).substringAfterLast(';')
    if (GROOVY_CONTROL_PREFIX.containsMatchIn(prefix)) return null
    val startCol = scoped.columnOffset + match.range.first
    val openParenCol = scoped.columnOffset + match.range.last
    val rawParams = extractBoundedGroovyParamList(masked, scoped.lineIndex, openParenCol, checkCancelled)
        ?: return null
    return GroovyMethodCandidate(
        match = GroovyDeclarationMatch(scoped.lineIndex + 1, startCol + 1),
        params = splitGroovyOutsideBrackets(rawParams) { it == ',' }.map(::parseGroovyParameter),
    )
}

internal fun findGroovyFieldMatch(
    sourcePath: Path,
    className: String,
    fieldName: String,
    checkCancelled: () -> Unit = {},
): GroovyDeclarationMatch? {
    checkCancelled()
    val content = runCatching { Files.readString(sourcePath, StandardCharsets.UTF_8) }.getOrNull() ?: return null
    return findGroovyFieldMatchInContent(content, className, fieldName, checkCancelled)
}

internal fun findGroovyFieldMatchInContent(
    content: String,
    className: String,
    fieldName: String,
    checkCancelled: () -> Unit = {},
): GroovyDeclarationMatch? {
    val masked = maskGroovyCommentsAndStringsPreservingColumns(content, checkCancelled)
    val scopedLines = collectScopedGroovyBodyLines(masked, className, checkCancelled)
    val escapedField = Regex.escape(fieldName)
    val pattern = Regex(
        """\b(?:def|public|protected|private|static|final|volatile|transient|[A-Za-z_][\w.<>\[\]?]*)\s+""" +
            """$escapedField\b(?![\s(]*\()""",
    )
    var parenDepth = 0
    for (scoped in scopedLines) {
        checkCancelled()
        // Mask (...) spans across class body lines so method/constructor parameter lists never match as fields.
        val chars = scoped.text.toCharArray()
        for (i in chars.indices) {
            val ch = chars[i]
            if (ch == '(') parenDepth++
            if (parenDepth > 0) chars[i] = ' '
            if (ch == ')') parenDepth = (parenDepth - 1).coerceAtLeast(0)
        }
        val fieldSearchText = String(chars)
        val match = pattern.findAll(fieldSearchText).firstOrNull { candidate ->
            val statementPrefix = fieldSearchText.substring(0, candidate.range.first).substringAfterLast(';')
            !GROOVY_CONTROL_PREFIX.containsMatchIn(statementPrefix)
        }
        if (match != null) {
            return GroovyDeclarationMatch(
                lineNumber = scoped.lineIndex + 1,
                columnNumber = scoped.columnOffset + match.range.first + 1,
            )
        }
    }
    return null
}

/**
 * Replaces comments and string literals (including Groovy slashy and dollar-slashy strings when lexing
 * succeeds) with spaces of identical length so every remaining code token keeps its exact 1-based column
 * coordinate in the original file. Falls back to the line-based scanner on incomplete lexical coverage.
 */
internal fun maskGroovyCommentsAndStringsPreservingColumns(
    content: String,
    checkCancelled: () -> Unit = {},
): List<String> {
    checkCancelled()
    val tokens = GroovyTokenIndex.build(content, checkCancelled)
    if (tokens.hasCompleteLexicalCoverage) {
        return GroovyTokenMasker.maskLines(content, tokens, checkCancelled)
    }
    val state = GroovyMaskState()
    return content.lines().map { line ->
        checkCancelled()
        maskLinePreservingColumns(line, state)
    }
}

private object GroovyTokenMasker {
    fun maskLines(content: String, tokens: GroovyTokenIndex, checkCancelled: () -> Unit): List<String> {
        val maskedChars = CharArray(content.length) { ' ' }
        tokens.visitCodeTokensOutsideGStrings { start, end ->
            checkCancelled()
            copyCodeSpan(content, maskedChars, start, end)
            true
        }
        return sliceLines(content, maskedChars, checkCancelled)
    }

    private fun copyCodeSpan(content: String, maskedChars: CharArray, start: Int, end: Int) {
        if (start !in 0 until end || end > content.length) return
        for (offset in start until end) {
            val ch = content[offset]
            if (!ch.isWhitespace()) maskedChars[offset] = ch
        }
    }

    private fun sliceLines(content: String, maskedChars: CharArray, checkCancelled: () -> Unit): List<String> {
        val masked = mutableListOf<String>()
        var lineStart = 0
        var index = 0
        while (index <= content.length) {
            val atEnd = index == content.length
            val isNewline = !atEnd && (content[index] == '\n' || content[index] == '\r')
            if (atEnd || isNewline) {
                checkCancelled()
                masked += String(maskedChars, lineStart, index - lineStart)
                if (!atEnd && content[index] == '\r' && content.getOrNull(index + 1) == '\n') index++
                lineStart = index + 1
            }
            index++
        }
        return masked
    }
}

/**
 * Collects column-accurate line slices that lie strictly at the direct class body depth of [className]
 * (excluding method bodies, nested inner classes, and sibling classes).
 */
internal fun collectScopedGroovyBodyLines(
    maskedLines: List<String>,
    className: String,
    checkCancelled: () -> Unit = {},
): List<ScopedGroovyLine> {
    val targetChain = className.substringAfterLast('.').split('$').filter { it.isNotEmpty() }
    val tracker = GroovyScopeTracker(targetChain, checkCancelled)
    maskedLines.forEachIndexed(tracker::processLine)
    return if (!tracker.sawAnyType && targetChain.size == 1) {
        maskedLines.mapIndexed { idx, line -> ScopedGroovyLine(idx, line, columnOffset = 0) }
    } else {
        tracker.matched
    }
}

private class GroovyMaskState(var inBlockComment: Boolean = false, var tripleQuote: Char? = null)

@Suppress("CyclomaticComplexMethod")
private fun maskLinePreservingColumns(line: String, state: GroovyMaskState): String {
    val out = CharArray(line.length) { ' ' }
    var singleLineQuote: Char? = null
    var i = 0
    while (i < line.length) {
        val ch = line[i]
        val next = line.getOrNull(i + 1)
        when {
            state.inBlockComment -> {
                if (ch == '*' && next == '/') {
                    state.inBlockComment = false
                    i += 2
                } else {
                    i++
                }
            }
            state.tripleQuote != null -> i = advanceTripleQuote(line, i, state)
            singleLineQuote != null -> {
                val (nextIdx, nextQuote) = advanceSingleLineQuote(line, i, singleLineQuote)
                i = nextIdx
                singleLineQuote = nextQuote
            }
            ch == '/' && next == '/' -> return String(out)
            ch == '/' && next == '*' -> {
                state.inBlockComment = true
                i += 2
            }
            (ch == '"' || ch == '\'') && next == ch && line.getOrNull(i + 2) == ch -> {
                state.tripleQuote = ch
                i += TRIPLE_QUOTE_LEN
            }
            ch == '"' || ch == '\'' -> {
                singleLineQuote = ch
                i++
            }
            else -> {
                out[i] = ch
                i++
            }
        }
    }
    return String(out)
}

private fun advanceTripleQuote(line: String, index: Int, state: GroovyMaskState): Int {
    val q = state.tripleQuote ?: return index + 1
    if (line[index] == '\\') return (index + 2).coerceAtMost(line.length)
    if (line[index] == q && line.getOrNull(index + 1) == q && line.getOrNull(index + 2) == q) {
        state.tripleQuote = null
        return index + TRIPLE_QUOTE_LEN
    }
    return index + 1
}

private fun advanceSingleLineQuote(line: String, index: Int, quote: Char): Pair<Int, Char?> = when {
    line[index] == '\\' -> (index + 2).coerceAtMost(line.length) to quote
    line[index] == quote -> (index + 1) to null
    else -> (index + 1) to quote
}

private data class ActiveGroovyType(val name: String, val bodyDepth: Int)
private data class GroovyMethodCandidate(val match: GroovyDeclarationMatch, val params: List<GroovyParsedParam>)
private data class GroovyParsedParam(val simpleType: String, val isVarArgs: Boolean)

private class GroovyScopeTracker(private val targetChain: List<String>, private val checkCancelled: () -> Unit) {
    private val activeTypes = ArrayDeque<ActiveGroovyType>()
    private var braceDepth = 0
    private var pendingType: String? = null
    var sawAnyType = false
        private set
    var targetClassDeclaration: GroovyDeclarationMatch? = null
        private set
    val matched = mutableListOf<ScopedGroovyLine>()

    fun processLine(index: Int, line: String) {
        checkCancelled()
        val declMatches = GROOVY_TYPE_DECL_REGEX.findAll(line).toList()
        var declCursor = 0
        val maskedBody = CharArray(line.length) { ' ' }
        var hasBodyChars = false

        for (i in line.indices) {
            declCursor = consumeTypeDeclarationsAt(index, i, declMatches, declCursor)
            if (processBodyChar(line[i], i, declMatches, maskedBody)) hasBodyChars = true
        }
        if (hasBodyChars) {
            matched += ScopedGroovyLine(index, String(maskedBody), columnOffset = 0)
        }
    }

    private fun consumeTypeDeclarationsAt(
        lineIndex: Int,
        col: Int,
        declMatches: List<MatchResult>,
        startCursor: Int,
    ): Int {
        var cursor = startCursor
        while (cursor < declMatches.size && col >= declMatches[cursor].range.first) {
            val decl = declMatches[cursor++]
            sawAnyType = true
            val declaredName = decl.groupValues[1]
            pendingType = declaredName
            val expectedChain = activeTypes.map { it.name } + declaredName
            if (targetClassDeclaration == null && expectedChain == targetChain) {
                targetClassDeclaration = GroovyDeclarationMatch(lineIndex + 1, decl.range.first + 1)
            }
        }
        return cursor
    }

    private fun processBodyChar(ch: Char, col: Int, declMatches: List<MatchResult>, maskedBody: CharArray): Boolean =
        when (ch) {
            '{' -> {
                braceDepth++
                pendingType?.let { name ->
                    activeTypes.addLast(ActiveGroovyType(name, braceDepth))
                    pendingType = null
                }
                false
            }
            '}' -> {
                if (activeTypes.lastOrNull()?.bodyDepth == braceDepth) activeTypes.removeLast()
                braceDepth = (braceDepth - 1).coerceAtLeast(0)
                false
            }
            else -> {
                val keep = isInTargetTypeBody() && !isInsideTypeHeader(col, declMatches)
                if (keep) maskedBody[col] = ch
                keep && !ch.isWhitespace()
            }
        }

    private fun isInTargetTypeBody(): Boolean =
        activeTypes.map { it.name } == targetChain && braceDepth == activeTypes.lastOrNull()?.bodyDepth

    private fun isInsideTypeHeader(col: Int, declMatches: List<MatchResult>): Boolean =
        declMatches.any { col in it.range }
}

private fun extractBoundedGroovyParamList(
    lines: List<String>,
    startLine: Int,
    openParenIndex: Int,
    checkCancelled: () -> Unit,
): String? {
    val sb = StringBuilder()
    var depth = 0
    val maxLine = (startLine + MAX_GROOVY_PARAM_SCAN_LINES).coerceAtMost(lines.size)
    for (lineIdx in startLine until maxLine) {
        checkCancelled()
        val line = lines[lineIdx]
        val startCol = if (lineIdx == startLine) openParenIndex else 0
        for (col in startCol until line.length) {
            if (sb.length >= MAX_GROOVY_PARAM_SCAN_CHARS) return null
            val ch = line[col]
            val closed = appendParamChar(ch, depth, sb)
            depth = closed.first
            if (closed.second) return sb.toString()
        }
        if (depth > 0 && sb.length < MAX_GROOVY_PARAM_SCAN_CHARS) sb.append(' ')
    }
    return null
}

private fun appendParamChar(ch: Char, currentDepth: Int, sb: StringBuilder): Pair<Int, Boolean> = when (ch) {
    '(' -> {
        if (currentDepth > 0) sb.append(ch)
        (currentDepth + 1) to false
    }
    ')' -> {
        val next = currentDepth - 1
        if (next == 0) {
            0 to true
        } else {
            if (next > 0) sb.append(ch)
            next to false
        }
    }
    else -> {
        if (currentDepth > 0) sb.append(ch)
        currentDepth to false
    }
}

private class BracketDepthState {
    var paren: Int = 0
    var bracket: Int = 0
    var brace: Int = 0
    var quote: Char? = null
    var escaped: Boolean = false
    var inDefaultValue: Boolean = false

    val isTopLevel: Boolean
        get() = quote == null && paren == 0 && bracket == 0 && brace == 0

    fun resetDefaultValue() {
        inDefaultValue = false
    }

    fun canStartGenericAt(text: String, index: Int): Boolean = when {
        !isTopLevel -> false
        !inDefaultValue -> true
        else -> {
            val prev = text.getOrNull(index - 1)
            when {
                prev == null -> false
                prev.isJavaIdentifierPart() || prev == '.' -> true
                else -> prev.isWhitespace() && isPrecededByNewTypeName(text, index)
            }
        }
    }

    @Suppress("ReturnCount")
    fun findMatchingGenericClose(text: String, openIndex: Int): Int? {
        if (!isSimpleAngleOpen(text, openIndex)) return null
        var depth = 1
        var pos = openIndex + 1
        while (pos < text.length) {
            val ch = text[pos]
            if (ch == '@') {
                pos = skipGenericTypeAnnotation(text, pos) ?: return null
                continue
            }
            when {
                ch == '<' -> if (isSimpleAngleOpen(text, pos)) depth++ else return null
                ch == '>' -> if (--depth == 0) return pos
                ch == '&' -> if (text.getOrNull(pos + 1) == '&') return null
                !isGenericArgChar(ch) -> return null
            }
            pos++
        }
        return null
    }

    private fun isPrecededByNewTypeName(text: String, index: Int): Boolean {
        var pos = skipBackwardWhitespace(text, index - 1)
        if (pos < 0 || !text[pos].isJavaIdentifierPart()) return false
        while (pos >= 0 && (text[pos].isJavaIdentifierPart() || text[pos] == '.')) pos--
        val afterKeyword = pos
        pos = skipBackwardWhitespace(text, pos)
        val keywordStart = pos - (NEW_KEYWORD.length - 1)
        val hasNewKeyword = pos < afterKeyword &&
            keywordStart >= 0 &&
            text.regionMatches(keywordStart, NEW_KEYWORD, 0, NEW_KEYWORD.length)
        val beforeKeyword = text.getOrNull(keywordStart - 1)
        return hasNewKeyword && (beforeKeyword == null || !beforeKeyword.isJavaIdentifierPart())
    }

    private fun skipBackwardWhitespace(text: String, fromIndex: Int): Int {
        var pos = fromIndex
        while (pos >= 0 && text[pos].isWhitespace()) pos--
        return pos
    }

    @Suppress("ReturnCount")
    private fun skipGenericTypeAnnotation(text: String, atIndex: Int): Int? {
        var pos = atIndex + 1
        while (pos < text.length && text[pos].isWhitespace()) pos++
        if (pos >= text.length || !text[pos].isJavaIdentifierStart()) return null
        val nameStart = pos
        while (pos < text.length && (text[pos].isJavaIdentifierPart() || text[pos] == '.')) pos++
        if (pos == nameStart || text[pos - 1] == '.') return null
        var lookahead = pos
        while (lookahead < text.length && text[lookahead].isWhitespace()) lookahead++
        return if (lookahead < text.length && text[lookahead] == '(') {
            skipBalancedParens(text, lookahead)
        } else {
            pos
        }
    }

    private fun skipBalancedParens(text: String, openParen: Int): Int? {
        var parenDepth = 0
        var pos = openParen
        while (pos < text.length) {
            when (text[pos]) {
                '\'', '"' -> pos = skipQuotedLiteral(text, pos)
                '(' -> {
                    parenDepth++
                    pos++
                }
                ')' -> {
                    parenDepth--
                    if (parenDepth == 0) return pos + 1
                    pos++
                }
                else -> pos++
            }
        }
        return null
    }

    private fun skipQuotedLiteral(text: String, quoteStart: Int): Int {
        val quote = text[quoteStart]
        var pos = quoteStart + 1
        while (pos < text.length) {
            val ch = text[pos]
            if (ch == '\\') {
                pos += 2
            } else if (ch == quote) {
                return pos + 1
            } else {
                pos++
            }
        }
        return text.length
    }

    private fun isSimpleAngleOpen(text: String, index: Int): Boolean {
        val next = text.getOrNull(index + 1) ?: return false
        return next != '<' && next != '=' && text.getOrNull(index - 1) != '<'
    }

    fun advance(ch: Char) {
        if (quote != null) {
            advanceInsideQuote(ch)
            return
        }
        if (ch == '\'' || ch == '"') {
            quote = ch
            return
        }
        if (ch == '=' && isTopLevel) {
            inDefaultValue = true
            return
        }
        updateDelimiterDepth(ch)
    }

    private fun updateDelimiterDepth(ch: Char) {
        when (ch) {
            '(' -> paren++
            ')' -> paren = (paren - 1).coerceAtLeast(0)
            '[' -> bracket++
            ']' -> bracket = (bracket - 1).coerceAtLeast(0)
            '{' -> brace++
            '}' -> brace = (brace - 1).coerceAtLeast(0)
        }
    }

    private fun isGenericArgChar(ch: Char): Boolean = ch.isJavaIdentifierPart() || ch.isWhitespace() || ch in ".,?[]"

    private fun advanceInsideQuote(ch: Char) {
        when {
            escaped -> escaped = false
            ch == '\\' -> escaped = true
            ch == quote -> quote = null
        }
    }
}

internal fun splitGroovyOutsideBrackets(text: String, isSeparator: (Char) -> Boolean): List<String> {
    if (text.isBlank()) return emptyList()
    val parts = mutableListOf<String>()
    val current = StringBuilder()
    val depth = BracketDepthState()
    var index = 0
    while (index < text.length) {
        val ch = text[index]
        if (depth.isTopLevel && isSeparator(ch)) {
            val part = current.toString().trim()
            if (part.isNotEmpty()) parts += part
            current.clear()
            depth.resetDefaultValue()
            index++
        } else if (ch == '<' && depth.canStartGenericAt(text, index)) {
            val closeIndex = depth.findMatchingGenericClose(text, index)
            if (closeIndex != null) {
                current.append(text, index, closeIndex + 1)
                index = closeIndex + 1
            } else {
                current.append(ch)
                index++
            }
        } else {
            depth.advance(ch)
            current.append(ch)
            index++
        }
    }
    val tail = current.toString().trim()
    if (tail.isNotEmpty()) parts += tail
    return parts
}

private fun parseGroovyParameter(rawParam: String): GroovyParsedParam {
    val withoutDefault = splitGroovyOutsideBrackets(rawParam) { it == '=' }.firstOrNull().orEmpty().trim()
    val tokens = splitGroovyOutsideBrackets(withoutDefault) { it.isWhitespace() }
        .dropWhile { it.startsWith("@") || it in GROOVY_PARAM_MODIFIERS }
    if (tokens.size < 2) return GroovyParsedParam(simpleType = "", isVarArgs = false)
    val typeText = tokens.dropLast(1).joinToString(" ").trim()
    val isVarArgs = typeText.endsWith("...")
    return GroovyParsedParam(simpleType = normalizeSimpleErasedType(typeText), isVarArgs = isVarArgs)
}

@Suppress("ReturnCount")
private fun selectGroovyMethodOverload(
    candidates: List<GroovyMethodCandidate>,
    parameterCount: Int?,
    parameterTypes: List<String>?,
): GroovyMethodCandidate? {
    if (candidates.isEmpty()) return null
    if (parameterTypes != null) {
        val expected = parameterTypes.map(::normalizeSimpleErasedType)
        val exact = candidates.filter { candidate ->
            candidate.params.size == expected.size &&
                candidate.params.indices.all { idx ->
                    val declared = candidate.params[idx].simpleType
                    declared.isEmpty() || declared == expected[idx]
                }
        }
        if (exact.size == 1) return exact.single()
        if (exact.size > 1) return null
        val varargs = candidates.filter { matchesGroovyVarargs(it, expected) }
        return varargs.singleOrNull()
    }
    val effectiveArity = parameterCount
    if (effectiveArity != null) {
        val sameArity = candidates.filter { it.params.size == effectiveArity }
        val varargs = candidates.filter { candidate ->
            candidate.params.lastOrNull()?.isVarArgs == true && effectiveArity >= candidate.params.size - 1
        }
        return (sameArity + varargs).distinct().singleOrNull()
    }
    return candidates.firstOrNull()
}

private fun matchesGroovyVarargs(candidate: GroovyMethodCandidate, expected: List<String>): Boolean {
    val last = candidate.params.lastOrNull() ?: return false
    if (!last.isVarArgs || expected.size < candidate.params.size - 1) return false
    val fixedCount = candidate.params.size - 1
    val prefixMatches = (0 until fixedCount).all { idx ->
        val declared = candidate.params[idx].simpleType
        declared.isEmpty() || declared == expected[idx]
    }
    if (!prefixMatches) return false
    val varargElem = last.simpleType.removeSuffix("[]")
    return (fixedCount until expected.size).all { idx ->
        varargElem.isEmpty() || expected[idx] == varargElem || expected[idx] == last.simpleType
    }
}
