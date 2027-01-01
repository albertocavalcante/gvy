// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

private val GROOVY_TYPE_DECL_REGEX = Regex("""\b(?:class|@?interface|trait|enum)\s+([A-Za-z_]\w*)\b""")
private val GROOVY_CONTROL_PREFIX = Regex("""^\s*(?:return|throw|assert|if|while|for|switch|catch|else|new)\b""")
private val GROOVY_PARAM_MODIFIERS = setOf("final", "def")

internal data class GroovyDeclarationMatch(val lineNumber: Int, val columnNumber: Int)

internal fun findGroovyClassMatch(sourcePath: Path, className: String): GroovyDeclarationMatch? {
    val content = runCatching { Files.readString(sourcePath, StandardCharsets.UTF_8) }.getOrNull() ?: return null
    val simpleName = className.substringAfterLast('.').substringAfterLast('$')
    val escapedName = Regex.escape(simpleName)
    val pattern = Regex("""\b(class|@?interface|trait|enum)\s+$escapedName\b""")
    val masked = maskGroovyCommentsPreservingColumns(content.lines())
    for ((index, line) in masked.withIndex()) {
        val match = pattern.find(line)
        if (match != null) return GroovyDeclarationMatch(lineNumber = index + 1, columnNumber = match.range.first + 1)
    }
    return null
}

internal fun findGroovyMethodMatch(
    sourcePath: Path,
    className: String,
    methodName: String,
    parameterCount: Int?,
    parameterTypes: List<String>?,
): GroovyDeclarationMatch? {
    val content = runCatching { Files.readString(sourcePath, StandardCharsets.UTF_8) }.getOrNull() ?: return null
    return findGroovyMethodMatchInContent(content, className, methodName, parameterCount, parameterTypes)
}

internal fun findGroovyMethodMatchInContent(
    content: String,
    className: String,
    methodName: String,
    parameterCount: Int?,
    parameterTypes: List<String>?,
): GroovyDeclarationMatch? {
    val masked = maskGroovyCommentsPreservingColumns(content.lines())
    val scopedLines = collectScopedLines(masked, className)
    val escapedMethod = Regex.escape(methodName)
    val pattern = Regex(
        """\b(?:def|public|protected|private|static|final|synchronized|abstract|native|strictfp|void|""" +
            """[A-Za-z_][\w.<>\[\]?]*)\s+$escapedMethod\s*\(""",
    )
    val candidates = scopedLines.mapNotNull { scoped ->
        val trimmed = scoped.text.trimStart()
        if (GROOVY_CONTROL_PREFIX.containsMatchIn(trimmed)) return@mapNotNull null
        val match = pattern.find(scoped.text) ?: return@mapNotNull null
        val startCol = scoped.columnOffset + match.range.first
        val openParenCol = scoped.columnOffset + match.range.last
        val rawParams = extractGroovyParamList(masked, scoped.lineIndex, openParenCol) ?: return@mapNotNull null
        GroovyMethodCandidate(
            match = GroovyDeclarationMatch(scoped.lineIndex + 1, startCol + 1),
            params = splitGroovyOutsideBrackets(rawParams) { it == ',' }.map(::parseGroovyParameter),
        )
    }
    return selectGroovyMethodOverload(candidates, parameterCount, parameterTypes)?.match
}

internal fun findGroovyFieldMatch(sourcePath: Path, className: String, fieldName: String): GroovyDeclarationMatch? {
    val content = runCatching { Files.readString(sourcePath, StandardCharsets.UTF_8) }.getOrNull() ?: return null
    return findGroovyFieldMatchInContent(content, className, fieldName)
}

internal fun findGroovyFieldMatchInContent(
    content: String,
    className: String,
    fieldName: String,
): GroovyDeclarationMatch? {
    val masked = maskGroovyCommentsPreservingColumns(content.lines())
    val scopedLines = collectScopedLines(masked, className)
    val escapedField = Regex.escape(fieldName)
    val pattern = Regex(
        """\b(?:def|public|protected|private|static|final|volatile|transient|[A-Za-z_][\w.<>\[\]?]*)\s+""" +
            """$escapedField\b(?![\s(]*\()""",
    )
    for (scoped in scopedLines) {
        if (!GROOVY_CONTROL_PREFIX.containsMatchIn(scoped.text.trimStart())) {
            val match = pattern.find(scoped.text)
            if (match != null) {
                return GroovyDeclarationMatch(
                    lineNumber = scoped.lineIndex + 1,
                    columnNumber = scoped.columnOffset + match.range.first + 1,
                )
            }
        }
    }
    return null
}

/**
 * Replaces `/* ... */` block comments and `// ...` line comments with spaces of identical length
 * so every non-comment character keeps its exact 1-based column coordinate in the original file.
 */
internal fun maskGroovyCommentsPreservingColumns(lines: List<String>): List<String> {
    var inBlockComment = false
    return lines.map { line ->
        val (masked, nextState) = maskCommentsOnLine(line, inBlockComment)
        inBlockComment = nextState
        masked
    }
}

private fun maskCommentsOnLine(line: String, startsInBlockComment: Boolean): Pair<String, Boolean> {
    val out = CharArray(line.length) { ' ' }
    var inBlock = startsInBlockComment
    var quote: Char? = null
    var i = 0
    while (i < line.length) {
        val ch = line[i]
        val next = line.getOrNull(i + 1)
        when {
            inBlock && ch == '*' && next == '/' -> {
                inBlock = false
                i += 2
            }
            inBlock -> i++
            quote != null -> {
                val (nextIndex, nextQuote) = copyQuotedChar(line, i, quote, out)
                i = nextIndex
                quote = nextQuote
            }
            ch == '"' || ch == '\'' -> {
                quote = ch
                out[i] = ch
                i++
            }
            ch == '/' && next == '/' -> return String(out) to false
            ch == '/' && next == '*' -> {
                inBlock = true
                i += 2
            }
            else -> {
                out[i] = ch
                i++
            }
        }
    }
    return String(out) to inBlock
}

private fun copyQuotedChar(line: String, index: Int, quote: Char, out: CharArray): Pair<Int, Char?> {
    val ch = line[index]
    out[index] = ch
    if (ch == '\\' && index + 1 < line.length) {
        out[index + 1] = line[index + 1]
        return (index + 2) to quote
    }
    return (index + 1) to (if (ch == quote) null else quote)
}

private data class ScopedGroovyLine(val lineIndex: Int, val text: String, val columnOffset: Int)
private data class ActiveGroovyType(val name: String, val bodyDepth: Int)
private data class GroovyMethodCandidate(val match: GroovyDeclarationMatch, val params: List<GroovyParsedParam>)
private data class GroovyParsedParam(val simpleType: String, val isVarArgs: Boolean)

private class GroovyScopeTracker(private val targetChain: List<String>) {
    private val activeTypes = ArrayDeque<ActiveGroovyType>()
    private var braceDepth = 0
    private var pendingType: String? = null
    var sawAnyType = false
        private set
    val matched = mutableListOf<ScopedGroovyLine>()

    fun processLine(index: Int, line: String) {
        val typeMatch = GROOVY_TYPE_DECL_REGEX.find(line)
        if (typeMatch != null) {
            pendingType = typeMatch.groupValues[1]
            sawAnyType = true
        }
        if (typeMatch == null && isInTargetTypeBody()) {
            matched += ScopedGroovyLine(index, line, columnOffset = 0)
        }
        scanBraces(index, line)
    }

    private fun isInTargetTypeBody(): Boolean =
        activeTypes.map { it.name } == targetChain && braceDepth == activeTypes.lastOrNull()?.bodyDepth

    private fun scanBraces(index: Int, line: String) {
        var quote: Char? = null
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                quote != null && ch == '\\' -> i++
                quote != null && ch == quote -> quote = null
                quote == null && (ch == '"' || ch == '\'') -> quote = ch
                quote == null && ch == '{' -> handleOpenBrace(index, line, i)
                quote == null && ch == '}' -> handleCloseBrace()
            }
            i++
        }
    }

    private fun handleOpenBrace(index: Int, line: String, bracePos: Int) {
        braceDepth++
        val openingType = pendingType ?: return
        activeTypes.addLast(ActiveGroovyType(openingType, braceDepth))
        pendingType = null
        if (isInTargetTypeBody() && bracePos + 1 < line.length) {
            val tail = line.substring(bracePos + 1)
            if (tail.isNotBlank()) matched += ScopedGroovyLine(index, tail, columnOffset = bracePos + 1)
        }
    }

    private fun handleCloseBrace() {
        if (activeTypes.lastOrNull()?.bodyDepth == braceDepth) activeTypes.removeLast()
        braceDepth = (braceDepth - 1).coerceAtLeast(0)
    }
}

private fun collectScopedLines(maskedLines: List<String>, className: String): List<ScopedGroovyLine> {
    val targetChain = className.substringAfterLast('.').split('$').filter { it.isNotEmpty() }
    val tracker = GroovyScopeTracker(targetChain)
    maskedLines.forEachIndexed(tracker::processLine)
    return if (!tracker.sawAnyType && targetChain.size == 1) {
        maskedLines.mapIndexed { idx, line -> ScopedGroovyLine(idx, line, columnOffset = 0) }
    } else {
        tracker.matched
    }
}

private fun extractGroovyParamList(lines: List<String>, startLine: Int, openParenIndex: Int): String? {
    val joined = lines.subList(startLine, lines.size).joinToString(" ")
    if (openParenIndex !in joined.indices || joined[openParenIndex] != '(') return null
    var depth = 0
    for (idx in openParenIndex until joined.length) {
        when (joined[idx]) {
            '(' -> depth++
            ')' -> {
                depth--
                if (depth == 0) return joined.substring(openParenIndex + 1, idx)
            }
        }
    }
    return null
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
    }
    val effectiveArity = parameterCount ?: parameterTypes?.size
    if (effectiveArity != null) {
        val sameArity = candidates.filter { it.params.size == effectiveArity }
        if (sameArity.size == 1) return sameArity.single()
        if (sameArity.isEmpty()) {
            val varargs = candidates.filter { candidate ->
                candidate.params.lastOrNull()?.isVarArgs == true && effectiveArity >= candidate.params.size - 1
            }
            return varargs.singleOrNull()
        }
        return null
    }
    return candidates.firstOrNull()
}
