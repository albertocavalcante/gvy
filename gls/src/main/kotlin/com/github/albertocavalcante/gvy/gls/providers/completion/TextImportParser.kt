// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.gvy.source.Utf16LineIndex

/**
 * Best-effort, token-aware import parsing for fallback scenarios when AST is unavailable.
 * Uses [GroovyTokenIndex] to ignore comments and string literals, supports multi-line and
 * aliased imports, and ignores static imports.
 */
internal object TextImportParser {
    private const val PACKAGE_KEYWORD = "package"
    private const val IMPORT_KEYWORD = "import"
    private const val STATIC_KEYWORD = "static"
    private const val AS_KEYWORD = "as"

    private val WHITESPACE = Regex("""\s+""")

    /**
     * Matches Groovy code declarations with optional modifiers, such as:
     *   class Foo
     *   public class Foo
     *   private static final class Foo
     *   def bar()
     *   public def bar()
     */
    private val CODE_DECLARATION_PATTERN =
        Regex("""^(?:(?:public|protected|private|static|final|abstract)\s+)*(class|interface|enum|trait|def)\b""")

    /**
     * Parses a Groovy source file content to extract package name and imports.
     * Handles comments, strings, aliased imports, and multi-line imports; ignores static imports.
     */
    fun parse(content: String): TextImportInfo = TextImportScanner(content).scan()

    private class TextImportScanner(private val content: String) {
        private val tokens = GroovyTokenIndex.build(content)
        private val lineIndex = Utf16LineIndex(content)

        private var packageName: String? = null
        private val explicitImports = mutableSetOf<String>()
        private val starImports = mutableSetOf<String>()

        private var pendingImport: String? = null
        private var pendingImportIsStatic = false

        fun scan(): TextImportInfo {
            var lineNumber = 0
            var keepScanning = true
            while (lineNumber < lineIndex.lineCount && keepScanning) {
                val codeLine = extractCodeLine(lineNumber)
                if (codeLine.isNotEmpty()) {
                    keepScanning = processCodeLine(codeLine)
                }
                lineNumber++
            }
            finalizePendingImport()
            return TextImportInfo(packageName, explicitImports, starImports)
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

        private fun processCodeLine(codeLine: String): Boolean {
            val segments = codeLine.split(';')
            var index = 0
            while (index < segments.size) {
                val segment = segments[index].trim()
                val terminatedBySemicolon = index < segments.lastIndex
                if (segment.isNotEmpty() && !processSegment(segment, terminatedBySemicolon)) {
                    return false
                }
                if (segment.isEmpty() && terminatedBySemicolon) {
                    finalizePendingImport()
                }
                index++
            }
            return true
        }

        private fun processSegment(segment: String, terminatedBySemicolon: Boolean): Boolean {
            val pending = pendingImport
            return if (pending != null) {
                handlePendingImport(pending, segment, terminatedBySemicolon)
            } else {
                handleStatement(segment, terminatedBySemicolon)
            }
        }

        private fun handlePendingImport(pending: String, segment: String, terminatedBySemicolon: Boolean): Boolean {
            if (isNewTopLevelStart(segment)) {
                finalizePendingImport()
                return handleStatement(segment, terminatedBySemicolon)
            }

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

        private fun handleStatement(segment: String, terminatedBySemicolon: Boolean): Boolean = when {
            startsWithKeyword(segment, PACKAGE_KEYWORD) -> {
                val value = segment.removePrefix(PACKAGE_KEYWORD).trim()
                if (value.isNotEmpty()) {
                    packageName = value.split(WHITESPACE).joinToString("")
                }
                true
            }

            startsWithKeyword(segment, IMPORT_KEYWORD) -> {
                handleImportStatement(segment.removePrefix(IMPORT_KEYWORD).trim(), terminatedBySemicolon)
                true
            }

            CODE_DECLARATION_PATTERN.containsMatchIn(segment) -> false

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
            val target = extractImportTarget(rawValue)
            if (target.isEmpty() || target.startsWith(".") || target.endsWith(".")) return
            if (target.endsWith(".*")) {
                starImports.add(target.removeSuffix(".*"))
            } else {
                explicitImports.add(target)
            }
        }

        private fun extractImportTarget(rawValue: String): String = rawValue
            .trim()
            .split(WHITESPACE)
            .filter { it.isNotEmpty() }
            .takeWhile { it != AS_KEYWORD }
            .joinToString("")

        private fun isNewTopLevelStart(segment: String): Boolean = startsWithKeyword(segment, PACKAGE_KEYWORD) ||
            startsWithKeyword(segment, IMPORT_KEYWORD) ||
            CODE_DECLARATION_PATTERN.containsMatchIn(segment)

        private fun startsWithKeyword(text: String, keyword: String): Boolean =
            text == keyword || (text.startsWith(keyword) && text[keyword.length].isWhitespace())
    }
}
