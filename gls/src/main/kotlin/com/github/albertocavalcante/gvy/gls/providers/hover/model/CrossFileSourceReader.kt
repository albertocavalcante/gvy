// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import com.github.albertocavalcante.gvy.gls.documentation.DocExtractor
import com.github.albertocavalcante.gvy.gls.documentation.Documentation
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets
import java.nio.file.FileSystemNotFoundException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

private const val MAX_CROSS_FILE_DOC_BYTES = 1024 * 1024
private val CONTROL_STATEMENT_PREFIX = Regex("""^\s*(?:return|throw|assert|if|while|for|switch|catch|else|new)\b""")
private val COMMENT_LINE_PREFIXES = listOf("//", "*", "/*")

internal data class CrossFileSourceContent(val text: String, val fromOpenBuffer: Boolean)

/**
 * Compiler-free open-buffer-first source reader for cross-file workspace Groovydoc extraction.
 *
 * Reads live unsaved edits from [DocumentProvider] first and only falls back to a bounded UTF-8 disk read
 * (at most 1 MiB, refusing symlinks and paths outside [allowedRoots]) on [Dispatchers.IO].
 */
internal object CrossFileSourceReader {

    suspend fun read(
        sourceName: String?,
        documentProvider: DocumentProvider,
        allowedRoots: List<Path> = emptyList(),
    ): CrossFileSourceContent? {
        val targetUri = resolveSourceUri(sourceName) ?: return null
        // Pure in-memory lookup first; zero filesystem I/O on the calling dispatcher.
        documentProvider.get(targetUri)?.let { openText ->
            return CrossFileSourceContent(openText, fromOpenBuffer = true)
        }
        return withContext(Dispatchers.IO) {
            findOpenBufferByNormalizedPath(targetUri, documentProvider)?.let { openText ->
                return@withContext CrossFileSourceContent(openText, fromOpenBuffer = true)
            }
            readBoundedDiskFile(targetUri, allowedRoots)?.let { diskText ->
                CrossFileSourceContent(diskText, fromOpenBuffer = false)
            }
        }
    }

    /**
     * Extracts documentation from [sourceText] for a declaration at [lineNumber]/[columnNumber], validating
     * the declaration pattern and falling back to a declaration scan when unsaved edits shifted the line.
     * Returns [Documentation.EMPTY] if the declaration no longer exists in [sourceText].
     */
    fun extractAtLineOrShifted(
        sourceText: String,
        lineNumber: Int,
        columnNumber: Int,
        descriptor: Triple<String, Boolean, Boolean>?,
    ): Documentation {
        if (descriptor == null) {
            return DocExtractor.extractDocumentationAtLine(sourceText, lineNumber, columnNumber)
        }
        val pattern = buildDeclarationPattern(descriptor.first, descriptor.second, descriptor.third)
            ?: return Documentation.EMPTY
        val lines = sourceText.lines()
        val lineIndex = lineNumber - 1
        return when {
            lineIndex in lines.indices && isMatchingDeclarationLine(lines[lineIndex], pattern, descriptor.third) ->
                DocExtractor.extractDocumentationAtLine(sourceText, lineNumber, columnNumber)
            else -> findShiftedDeclarationLine(lines, pattern, descriptor.third)
                ?.let { shiftedLine -> DocExtractor.extractDocumentationAtLine(sourceText, shiftedLine, 1) }
                ?: Documentation.EMPTY
        }
    }

    /**
     * Locates a 1-based line number for a declaration whose original line shifted in an unsaved open buffer.
     */
    fun findShiftedDeclarationLine(sourceText: String, simpleName: String, isType: Boolean, isMethod: Boolean): Int? {
        val pattern = buildDeclarationPattern(simpleName, isType, isMethod) ?: return null
        return findShiftedDeclarationLine(sourceText.lines(), pattern, isMethod)
    }

    internal fun resolveSourceUri(sourceName: String?): URI? {
        val raw = sourceName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parsed = try {
            URI(raw)
        } catch (_: URISyntaxException) {
            null
        }
        return when {
            parsed != null && parsed.scheme != null -> parsed
            else -> try {
                Path.of(raw).toAbsolutePath().normalize().toUri()
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    private fun findShiftedDeclarationLine(lines: List<String>, pattern: Regex, isMethod: Boolean): Int? {
        var inBlockComment = false
        for ((index, line) in lines.withIndex()) {
            val trimmed = line.trimStart()
            if (inBlockComment) {
                if ("*/" in trimmed) inBlockComment = false
            } else if (trimmed.startsWith("/*")) {
                if ("*/" !in trimmed.substring(2)) inBlockComment = true
            } else if (isMatchingDeclarationLine(line, pattern, isMethod)) {
                return index + 1
            }
        }
        return null
    }

    private fun buildDeclarationPattern(simpleName: String, isType: Boolean, isMethod: Boolean): Regex? {
        if (simpleName.isBlank()) return null
        val escaped = Regex.escape(simpleName)
        val annoPrefix = """^\s*(?:@[\w.]+(?:\([^)]*\))?\s+)*"""
        val methodMods = "(?:public|protected|private|static|final|synchronized|abstract|native|strictfp|def|void)"
        val fieldMods = "(?:public|protected|private|static|final|volatile|transient|def)"
        val typeLead = """[A-Za-z_][\w.<>\[\]?,\s]*"""
        return when {
            isType -> Regex("""$annoPrefix(?:[\w\s]*\b)?(?:class|interface|trait|enum|@interface)\s+$escaped\b""")
            isMethod -> Regex("""$annoPrefix(?:$methodMods\s+|$typeLead\s+)$escaped\s*\(""")
            else -> Regex("""$annoPrefix(?:$fieldMods\s+|$typeLead\s+)$escaped\b(?![\s(]*\()""")
        }
    }

    private fun isMatchingDeclarationLine(line: String, pattern: Regex, isMethod: Boolean): Boolean {
        val trimmed = line.trimStart()
        if (trimmed.isEmpty() || COMMENT_LINE_PREFIXES.any(trimmed::startsWith)) {
            return false
        }
        if (isMethod && CONTROL_STATEMENT_PREFIX.containsMatchIn(trimmed)) return false
        return pattern.containsMatchIn(line)
    }

    private fun findOpenBufferByNormalizedPath(targetUri: URI, documentProvider: DocumentProvider): String? {
        val targetPath = toRealOrNormalizedPath(targetUri) ?: return null
        return documentProvider.getAllUris().firstNotNullOfOrNull { openUri ->
            if (toRealOrNormalizedPath(openUri) == targetPath) documentProvider.get(openUri) else null
        }
    }

    @Suppress("ReturnCount")
    private fun readBoundedDiskFile(targetUri: URI, allowedRoots: List<Path>): String? {
        val rawPath = toRawNormalizedPath(targetUri) ?: return null
        return try {
            // Check NOFOLLOW_LINKS before any symlink resolution so symlinked files are rejected.
            if (!Files.isRegularFile(rawPath, LinkOption.NOFOLLOW_LINKS)) return null
            if (allowedRoots.isNotEmpty() && !isWithinAllowedRoots(rawPath, allowedRoots)) return null
            val bytes = Files.newInputStream(rawPath, LinkOption.NOFOLLOW_LINKS).use { input ->
                input.readNBytes(MAX_CROSS_FILE_DOC_BYTES + 1)
            }
            if (bytes.size > MAX_CROSS_FILE_DOC_BYTES) return null
            StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private fun isWithinAllowedRoots(rawPath: Path, allowedRoots: List<Path>): Boolean {
        val realPath = runCatching { rawPath.toRealPath() }.getOrNull() ?: return false
        return allowedRoots.any { root ->
            val realRoot = runCatching { root.toAbsolutePath().normalize().toRealPath() }.getOrNull()
                ?: return@any false
            realPath.startsWith(realRoot)
        }
    }

    private fun toRawNormalizedPath(uri: URI): Path? {
        if (uri.scheme != "file") return null
        return try {
            Path.of(uri).toAbsolutePath().normalize()
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: FileSystemNotFoundException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private fun toRealOrNormalizedPath(uri: URI): Path? {
        val rawPath = toRawNormalizedPath(uri) ?: return null
        return try {
            if (Files.exists(rawPath)) rawPath.toRealPath() else rawPath
        } catch (_: IOException) {
            rawPath
        } catch (_: SecurityException) {
            null
        }
    }
}
