// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

private val GROOVY_TYPE_DECL_REGEX = Regex("""\b(?:class|@?interface|trait|enum)\s+([A-Za-z_]\w*)\b""")
private val GROOVY_CONTROL_PREFIX = Regex("""^\s*(?:return|throw|assert|if|while|for|switch|catch|else|new)\b""")
private val GROOVY_PARAM_MODIFIERS = setOf("final", "def")
private const val MAX_GROOVY_PARAM_SCAN_LINES = 24
private const val MAX_GROOVY_PARAM_SCAN_CHARS = 2048
private const val TRIPLE_QUOTE_LEN = 3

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
    val masked = maskGroovyCommentsAndStringsPreservingColumns(content.lines(), checkCancelled)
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
    val masked = maskGroovyCommentsAndStringsPreservingColumns(content.lines(), checkCancelled)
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
    val masked = maskGroovyCommentsAndStringsPreservingColumns(content.lines(), checkCancelled)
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
 * Replaces `/* ... */` block comments, `// ...` line comments, and single/double/triple-quoted
 * string literals with spaces of identical length so every remaining token keeps its exact
 * 1-based column coordinate in the original file.
 */
internal fun maskGroovyCommentsAndStringsPreservingColumns(
    lines: List<String>,
    checkCancelled: () -> Unit = {},
): List<String> {
    val state = GroovyMaskState()
    return lines.map { line ->
        checkCancelled()
        maskLinePreservingColumns(line, state)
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

private fun splitGroovyOutsideBrackets(text: String, isSeparator: (Char) -> Boolean): List<String> {
    if (text.isBlank()) return emptyList()
    val parts = mutableListOf<String>()
    val current = StringBuilder()
    var angleDepth = 0
    var parenDepth = 0
    for (ch in text) {
        angleDepth = updateGroovyDepth(ch, '<', '>', angleDepth)
        parenDepth = updateGroovyDepth(ch, '(', ')', parenDepth)
        if (angleDepth == 0 && parenDepth == 0 && isSeparator(ch)) {
            val part = current.toString().trim()
            if (part.isNotEmpty()) parts += part
            current.clear()
        } else {
            current.append(ch)
        }
    }
    val tail = current.toString().trim()
    if (tail.isNotEmpty()) parts += tail
    return parts
}

private fun updateGroovyDepth(ch: Char, open: Char, close: Char, depth: Int): Int = when (ch) {
    open -> depth + 1
    close -> (depth - 1).coerceAtLeast(0)
    else -> depth
}

private fun parseGroovyParameter(rawParam: String): GroovyParsedParam {
    val withoutDefault = rawParam.substringBefore('=').trim()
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
