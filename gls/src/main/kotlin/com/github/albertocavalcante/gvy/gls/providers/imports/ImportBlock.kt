// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.imports

import com.github.albertocavalcante.gvy.source.Utf16LineIndex

/** One import statement of the block with the comment lines that travel with it. */
internal data class ImportEntry(
    val parsed: ImportLine,
    /** 0-based line of the statement. */
    val line: Int,
    /** Comment lines directly above the statement, with no blank line between. */
    val leadingComments: List<String>,
    /** The statement's line exactly as written, without its line break. */
    val statement: String,
) {
    val target: ImportTarget get() = parsed.target

    /** True when moving or dropping the statement would move or drop a comment. */
    val hasComment: Boolean get() = leadingComments.isNotEmpty() || parsed.trailing.isNotEmpty()
}

/**
 * The leading import region of a file: the imports after the optional shebang, header comments and `package`, up to
 * the first line that is neither an import, a comment nor blank. Later imports (scripts accept them after other
 * statements) are not part of the block.
 */
internal class ImportBlock(
    val entries: List<ImportEntry>,
    /** First line of the block, including the comments attached to its first import. */
    val firstLine: Int,
    val lastLine: Int,
    /** A comment between imports that belongs to no single import: reordering could separate it from its meaning. */
    val hasUnattributableComment: Boolean,
    /**
     * 0-based line of the first import when it sits immediately below a top-of-file license/copyright/SPDX header
     * (with no blank line between), or `-1` otherwise.
     */
    val detachedHeaderImportLine: Int = -1,
) {
    companion object {
        /** The block of [text], or null when it has no leading import. */
        fun parse(text: String): ImportBlock? = BlockScanner(text).scan()
    }
}

private class BlockScanner(private val text: String) {
    private val index = Utf16LineIndex(text)
    private val entries = mutableListOf<ImportEntry>()
    private val pendingComments = mutableListOf<String>()
    private var pendingStart = 0
    private var inBlockComment = false
    private var seenPackage = false
    private var danglingComment = false
    private var unattributable = false
    private var firstLine = 0
    private var pinnedHeaderEndLine = -1
    private var detachedHeaderImportLine = -1

    fun scan(): ImportBlock? {
        var line = 0
        while (index.lineLength(line) != null && accept(line)) line++
        return if (entries.isEmpty()) {
            null
        } else {
            ImportBlock(
                entries = entries.toList(),
                firstLine = firstLine,
                lastLine = entries.last().line,
                hasUnattributableComment = unattributable,
                detachedHeaderImportLine = detachedHeaderImportLine,
            )
        }
    }

    /** Reads one line; false stops the scan at it. */
    private fun accept(line: Int): Boolean {
        val start = index.lineStart(line)
        val raw = text.substring(start, start + checkNotNull(index.lineLength(line)))
        val trimmed = raw.trim()
        return when {
            inBlockComment -> acceptInsideBlockComment(line, raw, trimmed)
            trimmed.isEmpty() -> acceptBlank()
            line == 0 && trimmed.startsWith("#!") -> true
            trimmed.startsWith("//") -> acceptComment(line, raw)
            trimmed.startsWith("/*") -> acceptBlockCommentStart(line, raw, trimmed)
            entries.isEmpty() && isPackageLine(trimmed) -> acceptPackage()
            else -> acceptImport(line, raw)
        }
    }

    private fun acceptBlank(): Boolean {
        if (pendingComments.isNotEmpty() && entries.isNotEmpty()) danglingComment = true
        pendingComments.clear()
        return true
    }

    private fun acceptPackage(): Boolean {
        seenPackage = true
        pendingComments.clear()
        return true
    }

    private fun acceptComment(line: Int, raw: String): Boolean {
        if (pendingComments.isEmpty()) pendingStart = line
        pendingComments += raw
        return true
    }

    private fun acceptBlockCommentStart(line: Int, raw: String, trimmed: String): Boolean {
        val closesHere = closesAt(trimmed, 2) >= 0
        // Code after the closing marker shares the line with the comment; that is not an import block line.
        if (closesHere && !endsAtClose(trimmed, 2)) return false
        acceptComment(line, raw)
        inBlockComment = !closesHere
        if (closesHere) pinFileHeaderIfPresent(line)
        return true
    }

    private fun acceptInsideBlockComment(line: Int, raw: String, trimmed: String): Boolean {
        val closesHere = closesAt(trimmed, 0) >= 0
        if (closesHere && !endsAtClose(trimmed, 0)) return false
        acceptComment(line, raw)
        inBlockComment = !closesHere
        if (closesHere) pinFileHeaderIfPresent(line)
        return true
    }

    private fun acceptImport(line: Int, raw: String): Boolean {
        val parsed = ImportLineParser.parse(raw) ?: return false
        if (danglingComment) unattributable = true
        if (entries.isEmpty()) {
            pinFileHeaderIfPresent(line - 1)
            if (pendingComments.isEmpty() && pinnedHeaderEndLine == line - 1) {
                detachedHeaderImportLine = line
            }
            firstLine = if (pendingComments.isEmpty()) line else pendingStart
        }
        entries += ImportEntry(parsed, line, pendingComments.toList(), raw)
        pendingComments.clear()
        return true
    }

    /**
     * Keeps a top-of-file license, copyright, or SPDX header pinned above the import block so sorting never moves an
     * import above it.
     */
    private fun pinFileHeaderIfPresent(endLine: Int) {
        if (entries.isEmpty() && !seenPackage && isFileHeaderComment(pendingComments)) {
            pendingComments.clear()
            pinnedHeaderEndLine = endLine
        }
    }

    private fun closesAt(trimmed: String, from: Int): Int = trimmed.indexOf("*/", from)

    /** True when the first closing marker at or after [from] is the end of the line. */
    private fun endsAtClose(trimmed: String, from: Int): Boolean = closesAt(trimmed, from) == trimmed.length - 2

    private companion object {
        private const val PACKAGE_KEYWORD = "package"

        private val FILE_HEADER_MARKERS = listOf(
            "copyright",
            "©",
            "spdx-license-identifier",
            "spdx-filecopyrighttext",
            "licensed under",
            "apache license",
            "mit license",
            "bsd license",
            "mozilla public license",
            "gnu general public license",
            "gnu lesser general public license",
            "all rights reserved",
            "permission is hereby granted",
            "redistribution and use",
            "without warranty of any kind",
        )

        fun isFileHeaderComment(comments: List<String>): Boolean = comments.any { line ->
            FILE_HEADER_MARKERS.any { marker -> line.contains(marker, ignoreCase = true) }
        }

        /**
         * Linear, recursion-free check for a Groovy `package` header line (avoids both quadratic regex
         * backtracking and Java regex engine stack overflow on deeply dotted package names).
         */
        fun isPackageLine(trimmed: String): Boolean {
            if (!trimmed.startsWith(PACKAGE_KEYWORD)) return false
            val afterKeyword = PACKAGE_KEYWORD.length
            if (afterKeyword >= trimmed.length || !trimmed[afterKeyword].isWhitespace()) return false
            val commentStart = trimmed.indexOf("//", startIndex = afterKeyword)
            val bodyEnd = if (commentStart >= 0) commentStart else trimmed.length
            val body = trimmed.substring(afterKeyword, bodyEnd).trim().removeSuffix(";").trimEnd()
            return body.isNotEmpty() && body.split('.').all { segment ->
                val clean = segment.trim()
                clean.isNotEmpty() && clean.all { it.isLetterOrDigit() || it == '_' || it == '$' }
            }
        }
    }
}
