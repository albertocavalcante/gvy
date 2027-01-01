// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import com.github.albertocavalcante.gvy.common.io.ConfinedFiles
import com.github.albertocavalcante.gvy.gls.documentation.DocExtractor
import com.github.albertocavalcante.gvy.gls.documentation.Documentation
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.sources.collectScopedGroovyBodyLines
import com.github.albertocavalcante.gvy.gls.sources.findGroovyClassMatchInContent
import com.github.albertocavalcante.gvy.gls.sources.maskGroovyCommentsAndStringsPreservingColumns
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
private const val MAX_PARAM_SCAN_LINES = 24
private const val MAX_PARAM_SCAN_CHARS = 2048
private val CONTROL_STATEMENT_PREFIX = Regex("""^\s*(?:return|throw|assert|if|while|for|switch|catch|else|new)\b""")
private val PARAMETER_MODIFIERS = setOf("final", "def")
private val JVM_PRIMITIVES = mapOf(
    "Z" to "boolean",
    "B" to "byte",
    "C" to "char",
    "S" to "short",
    "I" to "int",
    "J" to "long",
    "F" to "float",
    "D" to "double",
)

internal data class CrossFileSourceContent(val text: String, val fromOpenBuffer: Boolean)

internal data class DeclarationLookupDescriptor(
    val simpleName: String,
    val isType: Boolean,
    val isMethod: Boolean,
    val parameterCount: Int? = null,
    val parameterTypes: List<String> = emptyList(),
    val enclosingClassName: String? = null,
)

/**
 * Compiler-free open-buffer-first source reader for cross-file workspace Groovydoc extraction.
 *
 * Reads live unsaved edits from [DocumentProvider] first and only falls back to a bounded UTF-8 disk read
 * (at most 1 MiB, failing closed when [allowedRoots] is empty, refusing symlinks and paths outside
 * [allowedRoots], using [SecureDirectoryStream] when supported by the filesystem) on [Dispatchers.IO].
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
     * the declaration pattern and falling back to a scoped unambiguous declaration scan when unsaved edits
     * shifted the line. Returns [Documentation.EMPTY] if the declaration no longer exists or is ambiguous.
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
        if (descriptor.isType) {
            val fullClassName = if (!descriptor.enclosingClassName.isNullOrBlank()) {
                "${descriptor.enclosingClassName}$${descriptor.simpleName}"
            } else {
                descriptor.simpleName
            }
            val match = findGroovyClassMatchInContent(sourceText, fullClassName) ?: return Documentation.EMPTY
            return DocExtractor.extractDocumentationAtLine(sourceText, match.lineNumber, match.columnNumber)
        }
        val pattern = buildDeclarationPattern(descriptor.simpleName, isType = false, descriptor.isMethod)
            ?: return Documentation.EMPTY
        val maskedLines = maskGroovyCommentsAndStringsPreservingColumns(sourceText.lines())
        val scopedCandidates = collectScopedCandidateLines(maskedLines, descriptor)
        val lineIndex = lineNumber - 1
        val exactMatch = scopedCandidates.firstOrNull { candidate ->
            candidate.lineIndex == lineIndex &&
                findMatchingColumnOnLine(maskedLines, candidate.lineIndex, candidate.text, pattern, descriptor) != null
        }
        return when {
            exactMatch != null -> DocExtractor.extractDocumentationAtLine(sourceText, lineNumber, columnNumber)
            else -> findUniqueShiftedMatch(maskedLines, scopedCandidates, pattern, descriptor)
                ?.let { (line, col) -> DocExtractor.extractDocumentationAtLine(sourceText, line, col) }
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

    private fun collectScopedCandidateLines(
        maskedLines: List<String>,
        descriptor: DeclarationLookupDescriptor,
    ): List<IndexedLine> {
        val owner = descriptor.enclosingClassName?.takeIf { it.isNotBlank() }
        return if (owner != null) {
            collectScopedGroovyBodyLines(maskedLines, owner).map { IndexedLine(it.lineIndex, it.text) }
        } else {
            maskedLines.mapIndexed { idx, line -> IndexedLine(idx, line) }
        }
    }

    private fun findUniqueShiftedMatch(
        maskedLines: List<String>,
        candidates: List<IndexedLine>,
        pattern: Regex,
        descriptor: DeclarationLookupDescriptor,
    ): Pair<Int, Int>? {
        val matches = mutableListOf<Pair<Int, Int>>()
        for (candidate in candidates) {
            val col = findMatchingColumnOnLine(maskedLines, candidate.lineIndex, candidate.text, pattern, descriptor)
            if (col != null) {
                matches += (candidate.lineIndex + 1) to col
                if (matches.size > 1) return null
            }
        }
        return matches.singleOrNull()
    }

    private fun buildDeclarationPattern(simpleName: String, isType: Boolean, isMethod: Boolean): Regex? {
        if (simpleName.isBlank()) return null
        val escaped = Regex.escape(simpleName)
        val annoPrefix = """(?:@[\w.]+(?:\([^)]*\))?\s+)*"""
        val methodMods = "(?:public|protected|private|static|final|synchronized|abstract|native|strictfp|def|void)"
        val fieldMods = "(?:public|protected|private|static|final|volatile|transient|def)"
        val typeLead = """[A-Za-z_][\w.<>\[\]?,\s]*"""
        return when {
            isType -> Regex("""$annoPrefix(?:[\w\s]*\b)?(?:class|interface|trait|enum|@interface)\s+$escaped\b""")
            isMethod -> Regex("""$annoPrefix(?:$methodMods\s+|$typeLead\s+)$escaped\s*\(""")
            else -> Regex("""$annoPrefix(?:$fieldMods\s+|$typeLead\s+)$escaped\b(?![\s(]*\()""")
        }
    }

    private fun findOpenBufferByNormalizedPath(targetUri: URI, documentProvider: DocumentProvider): String? {
        val targetPath = toRealOrNormalizedPath(targetUri) ?: return null
        return documentProvider.getAllUris().firstNotNullOfOrNull { openUri ->
            if (toRealOrNormalizedPath(openUri) == targetPath) documentProvider.get(openUri) else null
        }
    }

    private fun readBoundedDiskFile(targetUri: URI, allowedRoots: List<Path>): String? {
        // Fail closed when no trusted workspace roots exist; open buffers are still served above.
        if (allowedRoots.isEmpty()) return null
        val rawPath = toRawNormalizedPath(targetUri) ?: return null
        return try {
            val bytes = allowedRoots.firstNotNullOfOrNull { root -> readBoundedUnderRoot(rawPath, root) }
                ?: return null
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

private data class IndexedLine(val lineIndex: Int, val text: String)

private fun findMatchingColumnOnLine(
    maskedLines: List<String>,
    lineIndex: Int,
    lineText: String,
    pattern: Regex,
    descriptor: DeclarationLookupDescriptor,
): Int? {
    var matchedCol: Int? = null
    for (match in pattern.findAll(lineText)) {
        val stmtPrefix = lineText.substring(0, match.range.first).substringAfterLast(';')
        val isControl = descriptor.isMethod && CONTROL_STATEMENT_PREFIX.containsMatchIn(stmtPrefix)
        val paramsOk = !descriptor.isMethod ||
            matchesMethodParameters(maskedLines, lineIndex, match.range.last, descriptor)
        if (!isControl && paramsOk) {
            if (matchedCol != null) return null // Ambiguous multiple matches on same line
            matchedCol = match.range.first + 1
        }
    }
    return matchedCol
}

private fun matchesMethodParameters(
    lines: List<String>,
    lineIndex: Int,
    openParenIndex: Int,
    descriptor: DeclarationLookupDescriptor,
): Boolean {
    val expectedCount = descriptor.parameterCount ?: return true
    val paramListText = extractBoundedParameterListText(lines, lineIndex, openParenIndex) ?: return false
    val params = splitOutsideBrackets(paramListText) { it == ',' }
    if (params.size != expectedCount) return false
    return descriptor.parameterTypes.isEmpty() || params.indices.all { idx ->
        val expected = normalizeQualifiedErasedType(descriptor.parameterTypes.getOrNull(idx).orEmpty())
        val declared = extractDeclaredParameterType(params[idx])
        typesCompatible(expected, declared)
    }
}

private fun typesCompatible(expected: String, declared: String): Boolean {
    if (expected.isEmpty() || declared.isEmpty()) return true
    return if ('.' in declared && '.' in expected) {
        declared == expected
    } else {
        simpleErasedOf(declared) == simpleErasedOf(expected)
    }
}

private fun simpleErasedOf(qualifiedErased: String): String {
    var dims = 0
    var base = qualifiedErased
    while (base.endsWith("[]")) {
        base = base.removeSuffix("[]")
        dims++
    }
    return base.substringAfterLast('.').substringAfterLast('$') + "[]".repeat(dims)
}

private fun normalizeQualifiedErasedType(raw: String): String {
    var text = raw.trim()
    if (text.isEmpty()) return ""
    if (text.startsWith('[')) {
        var dims = 0
        while (dims < text.length && text[dims] == '[') dims++
        val comp = text.substring(dims)
        val base = when {
            comp.startsWith("L") && comp.endsWith(";") -> comp.substring(1, comp.length - 1).replace('/', '.')
            else -> JVM_PRIMITIVES[comp] ?: comp
        }
        return base + "[]".repeat(dims)
    }
    var dims = 0
    if (text.endsWith("...")) {
        text = text.removeSuffix("...").trimEnd()
        dims++
    }
    while (text.endsWith("[]")) {
        text = text.removeSuffix("[]").trimEnd()
        dims++
    }
    val withoutGenerics = text.substringBefore('<').trim()
    return withoutGenerics + "[]".repeat(dims)
}

private fun extractBoundedParameterListText(lines: List<String>, startLine: Int, openParenIndex: Int): String? {
    val sb = StringBuilder()
    var depth = 0
    val maxLine = (startLine + MAX_PARAM_SCAN_LINES).coerceAtMost(lines.size)
    for (lineIdx in startLine until maxLine) {
        val line = lines[lineIdx]
        val startCol = if (lineIdx == startLine) openParenIndex else 0
        for (col in startCol until line.length) {
            if (sb.length >= MAX_PARAM_SCAN_CHARS) return null
            val (nextDepth, closed) = appendBoundedParamChar(line[col], depth, sb)
            depth = nextDepth
            if (closed) return sb.toString()
        }
        if (depth > 0 && sb.length < MAX_PARAM_SCAN_CHARS) sb.append(' ')
    }
    return null
}

private fun appendBoundedParamChar(ch: Char, currentDepth: Int, sb: StringBuilder): Pair<Int, Boolean> = when (ch) {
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

private fun splitOutsideBrackets(text: String, isSeparator: (Char) -> Boolean): List<String> {
    if (text.isBlank()) return emptyList()
    val parts = mutableListOf<String>()
    val current = StringBuilder()
    var angleDepth = 0
    var parenDepth = 0
    for (ch in text) {
        angleDepth = when (ch) {
            '<' -> angleDepth + 1
            '>' -> (angleDepth - 1).coerceAtLeast(0)
            else -> angleDepth
        }
        parenDepth = when (ch) {
            '(' -> parenDepth + 1
            ')' -> (parenDepth - 1).coerceAtLeast(0)
            else -> parenDepth
        }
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

private fun extractDeclaredParameterType(rawParam: String): String {
    val withoutDefault = rawParam.substringBefore('=').trim()
    val tokens = splitOutsideBrackets(withoutDefault) { it.isWhitespace() }
        .dropWhile { it.startsWith("@") || it in PARAMETER_MODIFIERS }
    // Untyped / `def` Groovy parameters erase to java.lang.Object rather than wildcarding typed overloads.
    if (tokens.size < 2) return "java.lang.Object"
    return normalizeQualifiedErasedType(tokens.dropLast(1).joinToString(" "))
}

private sealed interface SecureReadOutcome {
    data class Read(val bytes: ByteArray) : SecureReadOutcome
    data object Rejected : SecureReadOutcome
    data object Unsupported : SecureReadOutcome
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
