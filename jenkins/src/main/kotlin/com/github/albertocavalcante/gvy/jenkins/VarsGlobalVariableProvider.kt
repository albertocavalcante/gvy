// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

@file:Suppress("TooGenericExceptionCaught") // File I/O uses catch-all for resilience

package com.github.albertocavalcante.gvy.jenkins

import arrow.core.Either
import arrow.core.getOrElse
import com.github.albertocavalcante.groovyparser.api.untrusted.UntrustedAstParser
import com.github.albertocavalcante.groovyparser.api.untrusted.UntrustedParseLimits
import com.github.albertocavalcante.groovyparser.api.untrusted.UntrustedParseResult
import com.github.albertocavalcante.gvy.common.io.ConfinedFiles
import com.github.albertocavalcante.gvy.common.text.ShebangUtils
import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.vladsch.flexmark.html2md.converter.FlexmarkHtmlConverter
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/**
 * Represents a parameter of a `call(...)` method parsed from a `vars/<name>.groovy` script.
 */
data class GlobalVariableParameter(val name: String, val type: String = "def", val defaultValue: String? = null)

/**
 * Represents a `call(...)` overload parsed from a `vars/<name>.groovy` script.
 */
data class GlobalVariableCallSignature(
    val parameters: List<GlobalVariableParameter> = emptyList(),
    val returnType: String = "def",
    val lineNumber: Int = 1,
)

/**
 * Represents a global variable from the vars/ directory.
 *
 * @param name The variable name (file basename without .groovy)
 * @param path Path to the .groovy file
 * @param documentation Documentation from companion .txt file (if any)
 * @param callLineNumber Line number of `call(...)` method (1-indexed), or 1 if not found
 * @param callSignatures Real `call(...)` signatures parsed from the `.groovy` script (including overloads)
 */
data class GlobalVariable(
    val name: String,
    val path: Path,
    val documentation: String = "",
    val callLineNumber: Int = 1,
    val callSignatures: List<GlobalVariableCallSignature> = emptyList(),
)

class VarsGlobalVariableProvider internal constructor(
    private val workspaceRoot: Path,
    private val onVariablesScan: () -> Unit,
) {
    constructor(workspaceRoot: Path) : this(workspaceRoot, {})

    private val logger = KotlinLogging.logger {}

    private data class FileStat(val name: String, val lastModifiedTime: FileTime, val size: Long)

    private data class GroovyFileEntry(val name: String, val path: Path)

    private data class VarsSnapshot(
        val stamp: List<FileStat>,
        val groovyFiles: List<GroovyFileEntry>,
        val txtNames: Set<String>,
    )

    private data class CachedVariables(val stamp: List<FileStat>, val variables: List<GlobalVariable>)

    private data class LoadedVariables(val variables: List<GlobalVariable>, val cacheable: Boolean)

    private data class ReadOutcome<T>(val value: T, val succeeded: Boolean)

    private data class CallMetadata(
        val callLineNumber: Int = DEFAULT_CALL_LINE,
        val callSignatures: List<GlobalVariableCallSignature> = emptyList(),
    )

    private data class CachedNames(val fileNames: List<String>, val names: Set<String>)

    private val variablesCache = SharedValue<CachedVariables?>(null)
    private val namesCache = SharedValue<CachedNames?>(null)

    // Reusable HTML to Markdown converter
    private val htmlToMarkdownConverter: FlexmarkHtmlConverter by lazy {
        FlexmarkHtmlConverter.builder().build()
    }

    fun getGlobalVariables(): List<GlobalVariable> {
        val varsDir = workspaceRoot.resolve(VARS_DIR_NAME)
        if (!ConfinedFiles.isConfinedDirectory(workspaceRoot, varsDir)) {
            if (variablesCache.value != null) {
                variablesCache.set(null)
            }
            return emptyList()
        }

        return Either.catch {
            val snapshot = snapshotVarsDir(varsDir)
            val cached = variablesCache.value
            if (cached != null && cached.stamp == snapshot.stamp) {
                cached.variables
            } else {
                onVariablesScan()
                val loaded = loadVariables(varsDir, snapshot)
                if (loaded.cacheable) {
                    variablesCache.set(CachedVariables(snapshot.stamp, loaded.variables))
                }
                loaded.variables
            }
        }.getOrElse { error ->
            logger.error(error) { "Failed to scan vars directory" }
            emptyList()
        }
    }

    /**
     * Returns the names of global variables defined in `vars/` without reading file contents,
     * converting documentation, or parsing Groovy ASTs.
     */
    fun getGlobalVariableNames(): Set<String> {
        val varsDir = workspaceRoot.resolve(VARS_DIR_NAME)
        if (!ConfinedFiles.isConfinedDirectory(workspaceRoot, varsDir)) {
            if (namesCache.value != null) {
                namesCache.set(null)
            }
            return emptySet()
        }

        return Either.catch {
            val groovyFileNames = listGroovyFileNames(varsDir)
            val cached = namesCache.value
            if (cached != null && cached.fileNames == groovyFileNames) {
                cached.names
            } else {
                val names = groovyFileNames
                    .map { it.removeSuffix(GROOVY_EXTENSION) }
                    .sortedWith(NAME_COMPARATOR)
                    .toSet()
                namesCache.set(CachedNames(groovyFileNames, names))
                names
            }
        }.getOrElse { error ->
            logger.error(error) { "Failed to list vars directory names" }
            emptySet()
        }
    }

    private fun snapshotVarsDir(varsDir: Path): VarsSnapshot {
        val entries = Files.list(varsDir).use { it.toList() }
        val stats = mutableListOf<FileStat>()
        val groovyFiles = mutableListOf<GroovyFileEntry>()
        val txtNames = mutableSetOf<String>()

        for (path in entries) {
            recordVarsEntry(path, stats, groovyFiles, txtNames)
        }

        stats.sortBy { it.name }
        return VarsSnapshot(stats, groovyFiles, txtNames)
    }

    private fun recordVarsEntry(
        path: Path,
        stats: MutableList<FileStat>,
        groovyFiles: MutableList<GroovyFileEntry>,
        txtNames: MutableSet<String>,
    ) {
        val fileName = path.fileName?.toString() ?: return
        val isGroovy = fileName.endsWith(GROOVY_EXTENSION)
        val isTxt = !isGroovy && fileName.endsWith(TXT_EXTENSION)
        if (!isGroovy && !isTxt) return

        val attrs = readRegularFileAttributes(path) ?: return
        stats.add(FileStat(fileName, attrs.lastModifiedTime(), attrs.size()))
        if (isGroovy) {
            groovyFiles.add(GroovyFileEntry(fileName.removeSuffix(GROOVY_EXTENSION), path))
        } else {
            txtNames.add(fileName)
        }
    }

    private fun readRegularFileAttributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            .takeIf { it.isRegularFile }
    } catch (e: IOException) {
        logger.debug { "Skipping unreadable vars entry $path: ${e.message}" }
        null
    }

    private fun listGroovyFileNames(varsDir: Path): List<String> = Files.list(varsDir).use { it.toList() }
        .mapNotNull { path ->
            path.fileName?.toString()?.takeIf {
                it.endsWith(GROOVY_EXTENSION) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
            }
        }
        .sorted()

    private fun loadVariables(varsDir: Path, snapshot: VarsSnapshot): LoadedVariables {
        var cacheable = true
        val variables = snapshot.groovyFiles
            .map { entry ->
                val docOutcome = if ("${entry.name}$TXT_EXTENSION" in snapshot.txtNames) {
                    readDocumentation(varsDir, entry.name)
                } else {
                    ReadOutcome("", succeeded = true)
                }
                val callOutcome = findCallMetadata(entry.path)
                if (!docOutcome.succeeded || !callOutcome.succeeded) {
                    cacheable = false
                }
                GlobalVariable(
                    name = entry.name,
                    path = entry.path,
                    documentation = docOutcome.value,
                    callLineNumber = callOutcome.value.callLineNumber,
                    callSignatures = callOutcome.value.callSignatures,
                )
            }
            .sortedWith(compareBy(NAME_COMPARATOR) { it.name })
        return LoadedVariables(variables, cacheable)
    }

    /**
     * Parses `call(...)` method signatures and line numbers from a vars script using [UntrustedAstParser].
     * Falls back to line 1 with no signatures if not found or if the file cannot be parsed.
     */
    private fun findCallMetadata(path: Path): ReadOutcome<CallMetadata> = try {
        val source = ConfinedFiles.readBoundedUtf8(path, MAX_VARS_SOURCE_BYTES)
        if (source == null) {
            logger.debug { "Skipping non-regular or oversized vars script $path" }
            ReadOutcome(CallMetadata(), succeeded = true)
        } else {
            ReadOutcome(
                value = findCallMetadataInSource(source, path.fileName?.toString() ?: path.toString()),
                succeeded = true,
            )
        }
    } catch (e: IOException) {
        logger.debug { "Failed to read $path for call method: ${e.message}" }
        ReadOutcome(CallMetadata(), succeeded = false)
    }

    private fun findCallMetadataInSource(source: String, fileName: String): CallMetadata {
        val preprocessed = ShebangUtils.replaceShebangWithEmptyLine(source)
        return when (val parsed = UntrustedAstParser.parse(preprocessed, fileName, CALL_PARSE_LIMITS)) {
            is UntrustedParseResult.Parsed -> extractCallMetadata(parsed, preprocessed)

            is UntrustedParseResult.Rejected -> {
                logger.debug { "Failed to parse $fileName for call method: ${parsed.reason}" }
                CallMetadata()
            }
        }
    }

    private fun extractCallMetadata(parsed: UntrustedParseResult.Parsed, source: String): CallMetadata {
        val module = parsed.module
        val sourceLines = source.lines()
        val allMethods = module.methods.orEmpty().asSequence() +
            module.classes.orEmpty().asSequence()
                .filter { it.isScript }
                .flatMap { it.methods.orEmpty().asSequence() }
        val signatures = allMethods
            .filter { it.name == CALL_METHOD_NAME && !it.isSynthetic && it.lineNumber > 0 }
            .map { method ->
                val returnType = if (method.isDynamicReturnType) {
                    "def"
                } else {
                    val ret = method.returnType
                    val base = if (ret.isArray) "${ret.componentType.nameWithoutPackage}[]" else ret.nameWithoutPackage
                    val args = ret.genericsTypes.orEmpty().map { it.type?.nameWithoutPackage ?: it.name ?: "?" }
                    formatTypeWithGenerics(base, args)
                }
                val params = method.parameters.orEmpty().map { param ->
                    val typeName = if (param.isDynamicTyped) {
                        "def"
                    } else {
                        val t = param.type
                        val base = if (t.isArray) "${t.componentType.nameWithoutPackage}[]" else t.nameWithoutPackage
                        val args = t.genericsTypes.orEmpty().map { it.type?.nameWithoutPackage ?: it.name ?: "?" }
                        formatTypeWithGenerics(base, args)
                    }
                    val defaultValue = param.takeIf { it.hasInitialExpression() }?.initialExpression?.let { init ->
                        val raw = sliceSingleLine(
                            sourceLines,
                            init.lineNumber,
                            init.columnNumber,
                            init.lastLineNumber,
                            init.lastColumnNumber,
                        ) ?: init.text
                        boundDefaultPreview(raw)
                    }
                    GlobalVariableParameter(name = param.name, type = typeName, defaultValue = defaultValue)
                }
                GlobalVariableCallSignature(params, returnType, method.lineNumber)
            }
            .distinctBy { Triple(it.lineNumber, it.returnType, it.parameters) }
            .sortedWith(compareBy<GlobalVariableCallSignature>({ it.lineNumber }, { it.parameters.size }))
            .toList()
        return CallMetadata(signatures.firstOrNull()?.lineNumber ?: DEFAULT_CALL_LINE, signatures)
    }

    /**
     * Read documentation from companion .txt file if it exists.
     */
    private fun readDocumentation(varsDir: Path, varName: String): ReadOutcome<String> {
        val txtFile = varsDir.resolve("$varName$TXT_EXTENSION")
        if (!Files.exists(txtFile, LinkOption.NOFOLLOW_LINKS)) {
            return ReadOutcome("", succeeded = false)
        }

        return try {
            val htmlContent = ConfinedFiles.readBoundedUtf8(txtFile, MAX_VARS_DOC_BYTES)
            if (htmlContent == null) {
                logger.debug { "Skipping non-regular or oversized documentation for $varName" }
                ReadOutcome("", succeeded = true)
            } else {
                ReadOutcome(convertHtmlToMarkdown(htmlContent), succeeded = true)
            }
        } catch (e: Exception) {
            logger.warn { "Failed to read documentation for $varName: ${e.message}" }
            ReadOutcome("", succeeded = false)
        }
    }

    /**
     * Convert HTML documentation to markdown using flexmark-html2md-converter.
     *
     * This properly handles complex HTML structures including:
     * - Paragraphs, headings, lists
     * - Bold, italic, code spans
     * - Links and images
     * - Tables (if present)
     * - HTML comments are automatically stripped
     */
    internal fun convertHtmlToMarkdown(html: String): String {
        if (html.isBlank()) return ""

        return try {
            htmlToMarkdownConverter.convert(html).trim()
        } catch (e: Exception) {
            logger.warn { "Failed to convert HTML to markdown: ${e.message}" }
            // Fallback: strip all HTML tags
            html.replace(HTML_TAG_PATTERN, "").trim()
        }
    }

    internal companion object {
        private const val VARS_DIR_NAME = "vars"
        private const val GROOVY_EXTENSION = ".groovy"
        private const val TXT_EXTENSION = ".txt"
        private const val CALL_METHOD_NAME = "call"
        private const val DEFAULT_CALL_LINE = 1
        internal const val MAX_VARS_SOURCE_BYTES = 1024L * 1024L
        internal const val MAX_VARS_DOC_BYTES = 512L * 1024L
        private const val MAX_VARS_SOURCE_CHARS = 1024 * 1024
        private const val MAX_VARS_NESTING = 100
        private const val MAX_VARS_STATEMENTS = 50_000
        private val CALL_PARSE_LIMITS = UntrustedParseLimits(
            maxChars = MAX_VARS_SOURCE_CHARS,
            maxNesting = MAX_VARS_NESTING,
            maxStatements = MAX_VARS_STATEMENTS,
        )
        private val NAME_COMPARATOR = compareBy<String>({ it.lowercase() }, { it })
        private val HTML_TAG_PATTERN = Regex("<[^>]+>")
    }
}

private const val MAX_DEFAULT_PREVIEW_CHARS = 32
private const val ELLIPSIS_LENGTH = 3
private val WHITESPACE_RUN_REGEX = Regex("\\s+")

private fun formatTypeWithGenerics(base: String, genericArgs: List<String>): String =
    if (genericArgs.isEmpty()) base else "$base<${genericArgs.joinToString(", ")}>"

private fun sliceSingleLine(lines: List<String>, startLine: Int, startCol: Int, endLine: Int, endCol: Int): String? {
    val invalidOrigin = startLine < 1 || startCol < 1
    if (invalidOrigin || endLine != startLine || endCol < startCol) return null
    val line = lines.getOrNull(startLine - 1) ?: return null
    val from = codePointColumnToUtf16Offset(line, startCol)
    val utf16SpanEnd = (from + (endCol - startCol)).coerceIn(from, line.length)
    val cpEnd = codePointColumnToUtf16Offset(line, endCol).coerceAtLeast(from)
    val quote = line.getOrNull(from)?.takeIf { it == '\'' || it == '"' }
    val to = if (quote != null && utf16SpanEnd > from + 1 && line[utf16SpanEnd - 1] == quote) utf16SpanEnd else cpEnd
    return line.substring(from, to).takeIf { it.isNotBlank() }
}

private fun codePointColumnToUtf16Offset(line: String, col1Based: Int): Int {
    val targetCodePoints = (col1Based - 1).coerceAtLeast(0)
    var offset = 0
    var count = 0
    while (offset < line.length && count < targetCodePoints) {
        offset += Character.charCount(line.codePointAt(offset))
        count++
    }
    return offset
}

private fun boundDefaultPreview(raw: String): String {
    val collapsed = raw.replace(WHITESPACE_RUN_REGEX, " ").trim()
    return if (collapsed.length > MAX_DEFAULT_PREVIEW_CHARS) {
        collapsed.take(MAX_DEFAULT_PREVIEW_CHARS - ELLIPSIS_LENGTH) + "..."
    } else {
        collapsed
    }
}
