// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

private const val MAX_SOURCE_SLICE_LENGTH = 256
private const val MIN_SLASHY_LENGTH = 2
private const val MIN_DOLLAR_SLASHY_LENGTH = 4
private const val MAX_UNICODE_DECODED_ITEMS = 4
private val UNICODE_ESCAPE_REGEX = Regex("""\\u([0-9a-fA-F]{4})""")

internal data class SourceSlice(
    val preview: String,
    val isSlashyRegex: Boolean,
    val isDollarSlashyRegex: Boolean,
    val unicodeEscapes: List<String> = emptyList(),
)

/**
 * Extracts a bounded source preview and regex-delimiter metadata for an AST node range,
 * converting 1-based code-point columns to UTF-16 indices so supplementary characters
 * (such as emoji) earlier on the line do not shift the slice.
 */
internal fun extractLiteralSourceSlice(
    sourceText: String?,
    startLine: Int,
    startCol: Int,
    endLine: Int,
    endCol: Int,
): SourceSlice? {
    val lines = sourceText?.lines()?.takeIf { startLine >= 1 && startCol >= 1 && endLine >= startLine && endCol >= 1 }
        ?: return null
    val firstIndex = startLine - 1
    val lastIndex = endLine - 1
    if (firstIndex !in lines.indices || lastIndex !in lines.indices) return null

    return if (firstIndex == lastIndex) {
        extractSingleLineSlice(lines[firstIndex], startCol, endCol)
    } else {
        extractMultiLineSlice(lines, firstIndex, startCol, lastIndex, endCol)
    }
}

private fun extractSingleLineSlice(line: String, startCol: Int, endCol: Int): SourceSlice? {
    val from = codePointColumnToUtf16(line, startCol)
    val to = codePointColumnToUtf16(line, endCol).coerceAtLeast(from)
    val trimmed = line.substring(from, to).trim()
    if (trimmed.isEmpty()) return null
    val isDollarSlashy = trimmed.length >= MIN_DOLLAR_SLASHY_LENGTH &&
        trimmed.startsWith("$/") &&
        trimmed.endsWith("/$")
    val isSlashy = !isDollarSlashy &&
        trimmed.length >= MIN_SLASHY_LENGTH &&
        trimmed.startsWith("/") &&
        trimmed.endsWith("/")
    return SourceSlice(
        preview = truncatePreview(trimmed),
        isSlashyRegex = isSlashy,
        isDollarSlashyRegex = isDollarSlashy,
        unicodeEscapes = extractUnicodeEscapes(trimmed),
    )
}

private fun extractMultiLineSlice(
    lines: List<String>,
    firstIndex: Int,
    startCol: Int,
    lastIndex: Int,
    endCol: Int,
): SourceSlice? {
    val firstLine = lines[firstIndex]
    val firstSegment = firstLine.substring(codePointColumnToUtf16(firstLine, startCol))
    val lastLine = lines[lastIndex]
    val lastSegment = lastLine.substring(0, codePointColumnToUtf16(lastLine, endCol))

    val firstTrimmed = firstSegment.trimStart()
    val lastTrimmed = lastSegment.trimEnd()
    val isDollarSlashy = firstTrimmed.startsWith("$/") && lastTrimmed.endsWith("/$")
    val isSlashy = !isDollarSlashy && firstTrimmed.startsWith("/") && lastTrimmed.endsWith("/")

    val previewRaw = buildString {
        append(firstSegment)
        for (i in (firstIndex + 1) until lastIndex) {
            if (length > MAX_SOURCE_SLICE_LENGTH) break
            append('\n').append(lines[i])
        }
        if (length <= MAX_SOURCE_SLICE_LENGTH) {
            append('\n').append(lastSegment)
        }
    }.trim()
    if (previewRaw.isEmpty()) return null
    val escapes = collectMultiLineUnicodeEscapes(firstSegment, lines, firstIndex, lastIndex, lastSegment)
    return SourceSlice(
        preview = truncatePreview(previewRaw),
        isSlashyRegex = isSlashy,
        isDollarSlashyRegex = isDollarSlashy,
        unicodeEscapes = escapes,
    )
}

private fun collectMultiLineUnicodeEscapes(
    firstSegment: String,
    lines: List<String>,
    firstIndex: Int,
    lastIndex: Int,
    lastSegment: String,
): List<String> {
    val found = LinkedHashSet<String>(MAX_UNICODE_DECODED_ITEMS)
    fun scan(segment: String) {
        for (escape in extractUnicodeEscapes(segment)) {
            if (found.size >= MAX_UNICODE_DECODED_ITEMS) return
            found += escape
        }
    }
    scan(firstSegment)
    for (i in (firstIndex + 1) until lastIndex) {
        if (found.size >= MAX_UNICODE_DECODED_ITEMS) break
        scan(lines[i])
    }
    if (found.size < MAX_UNICODE_DECODED_ITEMS) scan(lastSegment)
    return found.toList()
}

private fun extractUnicodeEscapes(text: String): List<String> = UNICODE_ESCAPE_REGEX.findAll(text)
    .filter { !hasOddPrecedingBackslashes(text, it.range.first) }
    .map { it.groupValues[1].uppercase() }
    .distinct()
    .take(MAX_UNICODE_DECODED_ITEMS)
    .toList()

private fun hasOddPrecedingBackslashes(text: String, index: Int): Boolean {
    var count = 0
    var i = index - 1
    while (i >= 0 && text[i] == '\\') {
        count++
        i--
    }
    return count % 2 == 1
}

private fun truncatePreview(text: String): String =
    if (text.length > MAX_SOURCE_SLICE_LENGTH) "${text.take(MAX_SOURCE_SLICE_LENGTH)}…" else text

private fun codePointColumnToUtf16(line: String, oneBasedColumn: Int): Int {
    val targetCodePoints = (oneBasedColumn - 1).coerceIn(0, line.codePointCount(0, line.length))
    return line.offsetByCodePoints(0, targetCodePoints)
}
