// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex

private const val IMPORT_KEYWORD = "import"
private const val STATIC_KEYWORD = "static"

/** `<word> <whitespace> <complete string literal> <whitespace>` anchored at the end of the prefix. */
private val COMPLETE_STRING_ARGUMENT = Regex(
    """\b(\w+)\s+(?:'{3}.*?'{3}|"{3}.*?"{3}|'(?:[^'\\]|\\.)*'|"(?:[^"\\]|\\.)*")(?:\s+\w+)?\s*$""",
)

/** Bounds `[start, end)` of [line] (0-based) within `content`, excluding any trailing `\r` or `\n`. */
internal class LineSlice(val start: Int, val end: Int) {
    val length: Int get() = end - start
}

/** Locates [line] (0-based) in [content] in one linear scan without splitting the whole file. */
internal fun lineSliceAt(content: String, line: Int): LineSlice? {
    if (line < 0) return null
    var currentLine = 0
    var start = 0
    var index = 0
    while (currentLine < line && index < content.length) {
        if (content[index] == '\n') {
            currentLine++
            start = index + 1
        }
        index++
    }
    if (currentLine != line) return null
    val lineFeed = content.indexOf('\n', start).let { if (it < 0) content.length else it }
    val end = if (lineFeed > start && content[lineFeed - 1] == '\r') lineFeed - 1 else lineFeed
    return LineSlice(start, end)
}

internal fun isCleanInsertionPosition(content: String, line: Int, character: Int): Boolean {
    val slice = lineSliceAt(content, line) ?: return true
    val safeChar = character.coerceIn(0, slice.length)
    val charBefore = if (safeChar > 0) content[slice.start + safeChar - 1] else ' '
    val charAfter = if (safeChar < slice.length) content[slice.start + safeChar] else ' '
    return !Character.isJavaIdentifierPart(charBefore) && !Character.isJavaIdentifierPart(charAfter)
}

internal fun detectImportCompletion(
    content: String,
    line: Int,
    character: Int,
    tokenIndex: GroovyTokenIndex?,
): CompletionProvider.ImportCompletionContext? {
    val slice = lineSliceAt(content, line) ?: return null
    val lineText = content.substring(slice.start, slice.end)
    val safeChar = character.coerceIn(0, lineText.length)
    val beforeCursor = lineText.substring(0, safeChar)
    val importColumn = lineText.indexOf(IMPORT_KEYWORD)
    if (!isImportLine(beforeCursor, importColumn, safeChar)) return null

    val offset = (slice.start + safeChar).coerceIn(0, content.length)
    val isInCommentOrString = tokenIndex?.isInCommentOrString(offset)
        ?: GroovyCodeScanner.isInCommentOrString(content, offset)
    if (isInCommentOrString) return null

    return parseImportCompletionContext(
        line = line,
        lineText = lineText,
        safeChar = safeChar,
        importColumn = importColumn,
    )
}

internal fun isPositionInsideStringLiteral(content: String, line: Int, character: Int): Boolean {
    val slice = lineSliceAt(content, line) ?: return false
    val currentLine = content.substring(slice.start, slice.end)
    val safeChar = character.coerceIn(0, currentLine.length)
    return GroovyCodeScanner.isInsideString(currentLine, safeChar)
}

internal fun isCommandExpressionPosition(content: String, line: Int, character: Int, methodName: String): Boolean {
    val slice = lineSliceAt(content, line) ?: return false
    val safeChar = character.coerceIn(0, slice.length)
    val prefix = content.substring(slice.start, slice.start + safeChar)
    if (GroovyCodeScanner.isInsideString(prefix, prefix.length)) return false
    // The only possible match ends at the cursor, so the captured word is the called method.
    return COMPLETE_STRING_ARGUMENT.find(prefix.trimStart())?.groupValues?.get(1) == methodName
}

private fun parseImportCompletionContext(
    line: Int,
    lineText: String,
    safeChar: Int,
    importColumn: Int,
): CompletionProvider.ImportCompletionContext? {
    if (importColumn == -1 || importColumn + IMPORT_KEYWORD.length > safeChar) {
        return null
    }

    val afterImportSlice = lineText.substring(importColumn + IMPORT_KEYWORD.length, safeChar)
    val afterImportTrimStart = afterImportSlice.indexOfFirst { !it.isWhitespace() }
    if (afterImportTrimStart == -1) {
        return CompletionProvider.ImportCompletionContext(
            prefix = "",
            isStatic = false,
            canSuggestStatic = true,
            line = line,
            replaceStartCharacter = safeChar,
            replaceEndCharacter = safeChar,
        )
    }

    val afterImportTrimmed = afterImportSlice.substring(afterImportTrimStart)
    val afterImportStart = importColumn + IMPORT_KEYWORD.length + afterImportTrimStart

    return if (hasCompleteStaticKeyword(afterImportTrimmed)) {
        parseStaticImportPrefix(
            line = line,
            lineText = lineText,
            safeChar = safeChar,
            afterImportStart = afterImportStart,
        )
    } else {
        parseNonStaticImportPrefix(
            line = line,
            safeChar = safeChar,
            afterImportTrimmed = afterImportTrimmed,
            afterImportStart = afterImportStart,
        )
    }
}

private fun parseStaticImportPrefix(
    line: Int,
    lineText: String,
    safeChar: Int,
    afterImportStart: Int,
): CompletionProvider.ImportCompletionContext {
    val afterStaticIndex = afterImportStart + STATIC_KEYWORD.length
    val afterStaticSlice = lineText.substring(afterStaticIndex, safeChar)
    val afterStaticTrimStart = afterStaticSlice.indexOfFirst { !it.isWhitespace() }
    if (afterStaticTrimStart == -1) {
        return CompletionProvider.ImportCompletionContext(
            prefix = "",
            isStatic = true,
            canSuggestStatic = false,
            line = line,
            replaceStartCharacter = safeChar,
            replaceEndCharacter = safeChar,
        )
    }

    val prefix = afterStaticSlice.substring(afterStaticTrimStart)
    val prefixStart = afterStaticIndex + afterStaticTrimStart
    return CompletionProvider.ImportCompletionContext(
        prefix = prefix,
        isStatic = true,
        canSuggestStatic = false,
        line = line,
        replaceStartCharacter = prefixStart,
        replaceEndCharacter = safeChar,
    )
}

private fun parseNonStaticImportPrefix(
    line: Int,
    safeChar: Int,
    afterImportTrimmed: String,
    afterImportStart: Int,
): CompletionProvider.ImportCompletionContext {
    val isTypingStatic = isTypingStaticKeyword(afterImportTrimmed)
    val prefix = if (isTypingStatic) "" else afterImportTrimmed
    val replaceStart = if (isTypingStatic) safeChar else afterImportStart
    return CompletionProvider.ImportCompletionContext(
        prefix = prefix,
        isStatic = false,
        canSuggestStatic = true,
        line = line,
        replaceStartCharacter = replaceStart,
        replaceEndCharacter = safeChar,
    )
}

private fun isImportLine(beforeCursor: String, importColumn: Int, safeChar: Int): Boolean {
    if (importColumn == -1 || importColumn + IMPORT_KEYWORD.length > safeChar) {
        return false
    }

    val trimmed = beforeCursor.trimStart()
    if (!trimmed.startsWith(IMPORT_KEYWORD)) {
        return false
    }

    return trimmed.length <= IMPORT_KEYWORD.length ||
        !Character.isJavaIdentifierPart(trimmed[IMPORT_KEYWORD.length])
}

private fun hasCompleteStaticKeyword(afterImportTrimmed: String): Boolean =
    afterImportTrimmed.startsWith(STATIC_KEYWORD) &&
        (
            afterImportTrimmed.length == STATIC_KEYWORD.length ||
                afterImportTrimmed[STATIC_KEYWORD.length].isWhitespace()
            )

private fun isTypingStaticKeyword(afterImportTrimmed: String): Boolean =
    !afterImportTrimmed.any { it.isWhitespace() } && STATIC_KEYWORD.startsWith(afterImportTrimmed)
