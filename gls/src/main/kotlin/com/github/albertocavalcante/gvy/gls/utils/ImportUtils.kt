// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.utils

import com.github.albertocavalcante.groovyparser.ast.ImportInfo
import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.groovyparser.tokens.TokenContext
import com.github.albertocavalcante.gvy.source.Utf16LineIndex
import com.github.albertocavalcante.gvy.source.Utf16Offset
import org.codehaus.groovy.ast.ModuleNode
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit

/**
 * Utilities for working with import statements in Groovy files.
 *
 * **Design:**
 * - Primary: Delegates to [ImportInfo.fromAst] for deterministic AST-based extraction.
 * - Fallback: Token-aware scanning via [GroovyTokenIndex] when AST is unavailable.
 */
object ImportUtils {
    private const val PACKAGE_KEYWORD = "package"
    private const val IMPORT_KEYWORD = "import"
    private const val STATIC_KEYWORD = "static"
    private const val AS_KEYWORD = "as"

    private val WHITESPACE = Regex("""\s+""")
    private val CODE_DECLARATION_PATTERN =
        Regex("""^(?:(?:public|protected|private|static|final|abstract)\s+)*(class|interface|enum|trait|def)\b""")

    /**
     * Extracts import information from AST (deterministic) or content (token-aware fallback).
     *
     * @param ast The ModuleNode if available (preferred)
     * @param content The file content (for shebang detection and fallback extraction)
     * @return Pair of (existing import FQNs, insert position)
     */
    fun extractImportInfo(ast: ModuleNode?, content: String): Pair<Set<String>, Position> = if (ast != null) {
        // DETERMINISTIC: Use AST-based extraction
        val info = ImportInfo.fromAst(ast)
        info.existingImports to importPosition(info.insertLine, content)
    } else {
        val tokens = GroovyTokenIndex.build(content)
        val lineIndex = Utf16LineIndex(content)
        val scan = ImportHeaderScanner(content, tokens, lineIndex).scan()
        scan.existingImports to computeInsertPosition(scan, content, tokens, lineIndex)
    }

    /**
     * Extracts existing import FQNs from AST (deterministic).
     * This is the preferred method when AST is available.
     *
     * @param ast The ModuleNode from parsing
     * @return Set of fully qualified names that are already imported
     */
    fun extractExistingImportsFromAst(ast: ModuleNode): Set<String> = ImportInfo.fromAst(ast).existingImports

    /**
     * Finds the import insertion position from AST (deterministic).
     * Returns position after the last import, or after package declaration.
     *
     * @param ast The ModuleNode from parsing
     * @return Position for inserting a new import
     */
    fun findImportInsertPositionFromAst(ast: ModuleNode): Position = Position(ImportInfo.fromAst(ast).insertLine, 0)

    // ============================================================================
    // TOKEN-AWARE FALLBACKS - Used when AST is unavailable (e.g., broken syntax)
    // ============================================================================

    /**
     * Extracts existing import FQNs from file content using [GroovyTokenIndex].
     * Ignores comments, string literals, static imports, and star imports, and strips `as Alias`.
     *
     * @param content The file content
     * @return Set of fully qualified names that are already imported
     */
    internal fun extractExistingImports(content: String): Set<String> {
        val tokens = GroovyTokenIndex.build(content)
        val lineIndex = Utf16LineIndex(content)
        return ImportHeaderScanner(content, tokens, lineIndex).scan().existingImports
    }

    /**
     * Finds the position where a new import should be inserted using [GroovyTokenIndex].
     * Ignores commented-out or string-literal imports and never inserts inside a block comment.
     *
     * @param content The file content
     * @return Position for inserting a new import
     */
    internal fun findImportInsertPosition(content: String): Position {
        val tokens = GroovyTokenIndex.build(content)
        val lineIndex = Utf16LineIndex(content)
        val scan = ImportHeaderScanner(content, tokens, lineIndex).scan()
        return computeInsertPosition(scan, content, tokens, lineIndex)
    }

    private fun computeInsertPosition(
        scan: HeaderScan,
        content: String,
        tokens: GroovyTokenIndex,
        lineIndex: Utf16LineIndex,
    ): Position {
        val candidateLine = when {
            scan.lastImportLine >= 0 -> scan.lastImportLine + 1
            scan.packageLine >= 0 -> scan.packageLine + 1
            else -> 0
        }
        val afterShebang = importPosition(candidateLine, content).line
        var safeLine = afterShebang
        while (safeLine < lineIndex.lineCount && isInsideOpenBlockComment(tokens, lineIndex.lineStart(safeLine))) {
            safeLine++
        }
        return Position(safeLine, 0)
    }

    private fun isInsideOpenBlockComment(tokens: GroovyTokenIndex, offset: Int): Boolean {
        val span = tokens.tokenAt(Utf16Offset(offset)) ?: return false
        return span.context == TokenContext.BlockComment && span.start < offset
    }

    /** A shebang must remain on the first line regardless of how the imports were extracted. */
    private fun importPosition(insertLine: Int, content: String): Position =
        if (insertLine == 0 && content.startsWith("#!")) Position(1, 0) else Position(insertLine, 0)

    /** Prepares edits for multiple import candidates, scanning the document once. */
    fun prepareImportEdit(content: String, insertPosition: Position): (String) -> TextEdit {
        val eol = if (content.contains("\r\n")) "\r\n" else "\n"
        val lines = content.lines()

        // Append after the last line when the insertion line is beyond EOF (e.g. `package foo` without a newline).
        if (insertPosition.line >= lines.size) {
            val end = Position(lines.lastIndex, lines.last().length)
            return { fqn -> TextEdit(Range(end, end), "${eol}import $fqn") }
        }
        return { fqn -> TextEdit(Range(insertPosition, insertPosition), "import $fqn$eol") }
    }

    private data class HeaderScan(val existingImports: Set<String>, val packageLine: Int, val lastImportLine: Int)

    private class ImportHeaderScanner(
        private val content: String,
        private val tokens: GroovyTokenIndex,
        private val lineIndex: Utf16LineIndex,
    ) {
        private val existingImports = mutableSetOf<String>()
        private var packageLine = -1
        private var lastImportLine = -1
        private var pendingImport: String? = null
        private var pendingImportIsStatic = false

        fun scan(): HeaderScan {
            var lineNumber = 0
            var keepScanning = true
            while (lineNumber < lineIndex.lineCount && keepScanning) {
                val codeLine = extractCodeLine(lineNumber)
                if (codeLine.isNotEmpty()) {
                    keepScanning = processCodeLine(codeLine, lineNumber)
                }
                lineNumber++
            }
            finalizePendingImport()
            return HeaderScan(existingImports, packageLine, lastImportLine)
        }

        private fun extractCodeLine(lineNumber: Int): String {
            val start = lineIndex.lineStart(lineNumber)
            val length = lineIndex.lineLength(lineNumber) ?: return ""
            val builder = StringBuilder(length)
            for (col in 0 until length) {
                val offset = start + col
                builder.append(if (tokens.isInCommentOrString(offset)) ' ' else content[offset])
            }
            return builder.toString().trim()
        }

        private fun processCodeLine(codeLine: String, lineNumber: Int): Boolean {
            val segments = codeLine.split(';')
            var index = 0
            while (index < segments.size) {
                val segment = segments[index].trim()
                val terminatedBySemicolon = index < segments.lastIndex
                if (segment.isNotEmpty() && !processSegment(segment, lineNumber, terminatedBySemicolon)) {
                    return false
                }
                if (segment.isEmpty() && terminatedBySemicolon) {
                    finalizePendingImport()
                }
                index++
            }
            return true
        }

        private fun processSegment(segment: String, lineNumber: Int, terminatedBySemicolon: Boolean): Boolean {
            val pending = pendingImport
            return if (pending != null) {
                handlePendingImport(pending, segment, lineNumber, terminatedBySemicolon)
            } else {
                handleStatement(segment, lineNumber, terminatedBySemicolon)
            }
        }

        private fun handlePendingImport(
            pending: String,
            segment: String,
            lineNumber: Int,
            terminatedBySemicolon: Boolean,
        ): Boolean {
            if (isNewTopLevelStart(segment)) {
                finalizePendingImport()
                return handleStatement(segment, lineNumber, terminatedBySemicolon)
            }

            lastImportLine = lineNumber
            val isStaticContinuation = pending.isEmpty() && startsWithKeyword(segment, STATIC_KEYWORD)
            val isStatic = pendingImportIsStatic || isStaticContinuation
            val normalizedSegment = if (isStaticContinuation) segment.removePrefix(STATIC_KEYWORD).trim() else segment
            if (normalizedSegment.isEmpty()) {
                pendingImportIsStatic = isStatic
            } else {
                val separator = if (pending.isEmpty() || pending.endsWith(".") || normalizedSegment.startsWith(".")) {
                    ""
                } else {
                    " "
                }
                consumeImportValue((pending + separator + normalizedSegment).trim(), isStatic, terminatedBySemicolon)
            }
            return true
        }

        private fun handleStatement(segment: String, lineNumber: Int, terminatedBySemicolon: Boolean): Boolean = when {
            startsWithKeyword(segment, PACKAGE_KEYWORD) -> {
                packageLine = lineNumber
                true
            }

            startsWithKeyword(segment, IMPORT_KEYWORD) -> {
                lastImportLine = lineNumber
                handleImportStatement(segment.removePrefix(IMPORT_KEYWORD).trim(), terminatedBySemicolon)
                true
            }

            isCodeDeclaration(segment) -> false

            else -> true
        }

        private fun handleImportStatement(afterImport: String, terminatedBySemicolon: Boolean) {
            val isStatic = startsWithKeyword(afterImport, STATIC_KEYWORD)
            val value = if (isStatic) afterImport.removePrefix(STATIC_KEYWORD).trim() else afterImport
            if (value.isEmpty()) {
                if (!terminatedBySemicolon) {
                    pendingImport = ""
                    pendingImportIsStatic = isStatic
                }
                return
            }
            consumeImportValue(value, isStatic, terminatedBySemicolon)
        }

        private fun consumeImportValue(value: String, isStatic: Boolean, terminatedBySemicolon: Boolean) {
            val continues = !terminatedBySemicolon && (value.endsWith(".") || value.endsWith("\\"))
            val cleaned = value.removeSuffix("\\").trim()
            if (continues) {
                pendingImport = cleaned
                pendingImportIsStatic = isStatic
            } else {
                if (!isStatic) {
                    recordImport(cleaned)
                }
                clearPending()
            }
        }

        private fun finalizePendingImport() {
            val pending = pendingImport
            val shouldRecord = pending != null && !pendingImportIsStatic && pending.isNotBlank()
            if (shouldRecord && !pending.endsWith(".")) {
                recordImport(pending)
            }
            clearPending()
        }

        private fun clearPending() {
            pendingImport = null
            pendingImportIsStatic = false
        }

        private fun recordImport(rawValue: String) {
            val target = rawValue
                .trim()
                .split(WHITESPACE)
                .filter { it.isNotEmpty() }
                .takeWhile { it != AS_KEYWORD }
                .joinToString("")
            val isValidExplicit = target.isNotEmpty() && !target.startsWith(".") && !target.endsWith(".")
            if (isValidExplicit && !target.endsWith(".*")) {
                existingImports.add(target)
            }
        }

        private fun isNewTopLevelStart(segment: String): Boolean = startsWithKeyword(segment, PACKAGE_KEYWORD) ||
            startsWithKeyword(segment, IMPORT_KEYWORD) ||
            isCodeDeclaration(segment)

        private fun isCodeDeclaration(segment: String): Boolean = CODE_DECLARATION_PATTERN.containsMatchIn(segment) ||
            (segment.startsWith("@") && !segment.startsWith("@interface"))

        private fun startsWithKeyword(text: String, keyword: String): Boolean =
            text == keyword || (text.startsWith(keyword) && text[keyword.length].isWhitespace())
    }
}
