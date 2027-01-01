// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import com.github.albertocavalcante.gvy.common.io.ConfinedFiles
import com.github.albertocavalcante.gvy.gls.documentation.DocExtractor
import com.github.albertocavalcante.gvy.gls.documentation.Documentation
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets
import java.nio.file.FileSystemNotFoundException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView

private const val MAX_CROSS_FILE_DOC_BYTES = 1024 * 1024
private val CONTROL_STATEMENT_PREFIX = Regex("""^\s*(?:return|throw|assert|if|while|for|switch|catch|else|new)\b""")
private val COMMENT_LINE_PREFIXES = listOf("//", "*", "/*")
private val PARAMETER_MODIFIERS = setOf("final", "def")

internal data class CrossFileSourceContent(val text: String, val fromOpenBuffer: Boolean)

internal data class DeclarationLookupDescriptor(
    val simpleName: String,
    val isType: Boolean,
    val isMethod: Boolean,
    val parameterCount: Int? = null,
    val parameterTypes: List<String> = emptyList(),
)

/**
 * Compiler-free open-buffer-first source reader for cross-file workspace Groovydoc extraction.
 *
 * Reads live unsaved edits from [DocumentProvider] first and only falls back to a bounded UTF-8 disk read
 * (at most 1 MiB, refusing symlinks and paths outside [allowedRoots], using [SecureDirectoryStream] when
 * supported by the filesystem) on [Dispatchers.IO].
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
        descriptor: DeclarationLookupDescriptor?,
    ): Documentation {
        if (descriptor == null) {
            return DocExtractor.extractDocumentationAtLine(sourceText, lineNumber, columnNumber)
        }
        val pattern = buildDeclarationPattern(descriptor.simpleName, descriptor.isType, descriptor.isMethod)
            ?: return Documentation.EMPTY
        val lines = sourceText.lines()
        val lineIndex = lineNumber - 1
        return when {
            lineIndex in lines.indices && isMatchingDeclaration(lines, lineIndex, pattern, descriptor) ->
                DocExtractor.extractDocumentationAtLine(sourceText, lineNumber, columnNumber)
            else -> findShiftedDeclarationLine(lines, pattern, descriptor)
                ?.let { shiftedLine -> DocExtractor.extractDocumentationAtLine(sourceText, shiftedLine, 1) }
                ?: Documentation.EMPTY
        }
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

    private fun findShiftedDeclarationLine(
        lines: List<String>,
        pattern: Regex,
        descriptor: DeclarationLookupDescriptor,
    ): Int? {
        var inBlockComment = false
        for ((index, line) in lines.withIndex()) {
            val trimmed = line.trimStart()
            if (inBlockComment) {
                if ("*/" in trimmed) inBlockComment = false
            } else if (trimmed.startsWith("/*")) {
                if ("*/" !in trimmed.substring(2)) inBlockComment = true
            } else if (isMatchingDeclaration(lines, index, pattern, descriptor)) {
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

    private fun isMatchingDeclaration(
        lines: List<String>,
        lineIndex: Int,
        pattern: Regex,
        descriptor: DeclarationLookupDescriptor,
    ): Boolean {
        val line = lines[lineIndex]
        val trimmed = line.trimStart()
        val skipped = trimmed.isEmpty() ||
            COMMENT_LINE_PREFIXES.any(trimmed::startsWith) ||
            (descriptor.isMethod && CONTROL_STATEMENT_PREFIX.containsMatchIn(trimmed))
        if (skipped) return false
        val match = pattern.find(line) ?: return false
        return !descriptor.isMethod || matchesMethodParameters(lines, lineIndex, match.range.last, descriptor)
    }

    private fun findOpenBufferByNormalizedPath(targetUri: URI, documentProvider: DocumentProvider): String? {
        val targetPath = toRealOrNormalizedPath(targetUri) ?: return null
        return documentProvider.getAllUris().firstNotNullOfOrNull { openUri ->
            if (toRealOrNormalizedPath(openUri) == targetPath) documentProvider.get(openUri) else null
        }
    }

    private fun readBoundedDiskFile(targetUri: URI, allowedRoots: List<Path>): String? {
        val rawPath = toRawNormalizedPath(targetUri) ?: return null
        return try {
            val bytes = readBoundedRawOrConfinedBytes(rawPath, allowedRoots) ?: return null
            StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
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

private fun matchesMethodParameters(
    lines: List<String>,
    lineIndex: Int,
    openParenIndex: Int,
    descriptor: DeclarationLookupDescriptor,
): Boolean {
    val expectedCount = descriptor.parameterCount ?: return true
    val paramListText = extractParameterListText(lines, lineIndex, openParenIndex) ?: return false
    val params = splitOutsideBrackets(paramListText) { it == ',' }
    if (params.size != expectedCount) return false
    return descriptor.parameterTypes.isEmpty() || params.indices.all { idx ->
        val expected = descriptor.parameterTypes.getOrNull(idx).orEmpty()
        val declared = extractDeclaredParameterSimpleType(params[idx])
        expected.isEmpty() || declared.isEmpty() || declared == expected
    }
}

private fun extractParameterListText(lines: List<String>, startLine: Int, openParenIndex: Int): String? {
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

private fun splitOutsideBrackets(text: String, isSeparator: (Char) -> Boolean): List<String> {
    if (text.isBlank()) return emptyList()
    val parts = mutableListOf<String>()
    val current = StringBuilder()
    var angleDepth = 0
    var parenDepth = 0
    for (ch in text) {
        angleDepth = updateDepth(ch, '<', '>', angleDepth)
        parenDepth = updateDepth(ch, '(', ')', parenDepth)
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

private fun updateDepth(ch: Char, open: Char, close: Char, depth: Int): Int = when (ch) {
    open -> depth + 1
    close -> (depth - 1).coerceAtLeast(0)
    else -> depth
}

private fun extractDeclaredParameterSimpleType(rawParam: String): String {
    val withoutDefault = rawParam.substringBefore('=').trim()
    val tokens = splitOutsideBrackets(withoutDefault) { it.isWhitespace() }
        .dropWhile { it.startsWith("@") || it in PARAMETER_MODIFIERS }
    if (tokens.size < 2) return ""
    val typeText = tokens.dropLast(1).joinToString(" ").trim()
    val varargs = typeText.endsWith("...")
    val normalized = typeText.removeSuffix("...").substringBefore('<').trim()
    val base = normalized.substringAfterLast('.').substringAfterLast('$')
    return if (varargs) "$base[]" else base
}

private sealed interface SecureReadOutcome {
    data class Read(val bytes: ByteArray) : SecureReadOutcome
    data object Rejected : SecureReadOutcome
    data object Unsupported : SecureReadOutcome
}

private fun readBoundedRawOrConfinedBytes(rawPath: Path, allowedRoots: List<Path>): ByteArray? {
    if (allowedRoots.isEmpty()) {
        if (!Files.isRegularFile(rawPath, LinkOption.NOFOLLOW_LINKS)) return null
        return Files.newInputStream(rawPath, LinkOption.NOFOLLOW_LINKS).use { input ->
            input.readNBytes(MAX_CROSS_FILE_DOC_BYTES + 1).takeIf { it.size <= MAX_CROSS_FILE_DOC_BYTES }
        }
    }
    return allowedRoots.firstNotNullOfOrNull { root -> readBoundedUnderRoot(rawPath, root) }
}

@Suppress("ReturnCount")
private fun readBoundedUnderRoot(rawPath: Path, root: Path): ByteArray? {
    val normalizedRawRoot = root.toAbsolutePath().normalize()
    val realRoot = runCatching { normalizedRawRoot.toRealPath() }.getOrNull() ?: return null
    val relative = when {
        rawPath.startsWith(realRoot) -> realRoot.relativize(rawPath)
        rawPath.startsWith(normalizedRawRoot) -> normalizedRawRoot.relativize(rawPath)
        else -> null
    }?.takeIf { it.nameCount > 0 } ?: return null

    val secureOutcome = Files.newDirectoryStream(realRoot).use { rootStream ->
        val secureRoot = rootStream as? SecureDirectoryStream<Path> ?: return@use SecureReadOutcome.Unsupported
        readSegmentsFromSecureStream(secureRoot, relative, 0)
    }
    return when (secureOutcome) {
        is SecureReadOutcome.Read -> secureOutcome.bytes
        SecureReadOutcome.Rejected -> null
        SecureReadOutcome.Unsupported -> ConfinedFiles.resolveConfined(realRoot, relative)?.let { confined ->
            ConfinedFiles.readBoundedBytes(confined, MAX_CROSS_FILE_DOC_BYTES.toLong())
        }
    }
}

@Suppress("ReturnCount")
private fun readSegmentsFromSecureStream(
    dirStream: SecureDirectoryStream<Path>,
    relativePath: Path,
    segmentIndex: Int,
): SecureReadOutcome {
    val segment = relativePath.getName(segmentIndex)
    val attrs = dirStream
        .getFileAttributeView(segment, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
        .readAttributes()
    if (segmentIndex == relativePath.nameCount - 1) {
        if (!attrs.isRegularFile) return SecureReadOutcome.Rejected
        val options = setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        return dirStream.newByteChannel(segment, options).use { channel ->
            val bytes = Channels.newInputStream(channel).readNBytes(MAX_CROSS_FILE_DOC_BYTES + 1)
            if (bytes.size > MAX_CROSS_FILE_DOC_BYTES) {
                SecureReadOutcome.Rejected
            } else {
                SecureReadOutcome.Read(bytes)
            }
        }
    }
    if (!attrs.isDirectory) return SecureReadOutcome.Rejected
    return dirStream.newDirectoryStream(segment, LinkOption.NOFOLLOW_LINKS).use { nextDir ->
        readSegmentsFromSecureStream(nextDir, relativePath, segmentIndex + 1)
    }
}
