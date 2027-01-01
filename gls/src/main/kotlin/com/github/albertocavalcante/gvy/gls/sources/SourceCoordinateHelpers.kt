// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import com.github.albertocavalcante.gvy.gls.documentation.DocExtractor
import io.github.oshai.kotlinlogging.KotlinLogging
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.FileSystemNotFoundException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

private val logger = KotlinLogging.logger {}
private const val MIN_MAVEN_COORDINATE_PARTS = 3
private const val JAR_FILE_PREFIX = "jar:file:"
internal const val MAX_JAVA_PARSE_CHARACTERS = 1024 * 1024
private const val MAX_JAVA_PARSE_BYTES = 4 * MAX_JAVA_PARSE_CHARACTERS

private val JVM_PRIMITIVE_DESCRIPTORS = mapOf(
    "Z" to "boolean",
    "B" to "byte",
    "C" to "char",
    "S" to "short",
    "I" to "int",
    "J" to "long",
    "F" to "float",
    "D" to "double",
)

internal fun readBoundedJavaSource(path: Path): String? {
    val resolved = path.toRealPath()
    if (
        !Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS) ||
        Files.size(resolved) > MAX_JAVA_PARSE_BYTES
    ) {
        return null
    }
    val bytes = Files.newInputStream(resolved, LinkOption.NOFOLLOW_LINKS).use {
        it.readNBytes(MAX_JAVA_PARSE_BYTES + 1)
    }
    if (bytes.size > MAX_JAVA_PARSE_BYTES) return null
    return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
}

internal fun decodeJvmArrayDescriptor(descriptor: String): String {
    var dims = 0
    while (dims < descriptor.length && descriptor[dims] == '[') dims++
    val component = descriptor.substring(dims)
    val base = when {
        component.startsWith("L") && component.endsWith(";") ->
            component
                .substring(1, component.length - 1)
                .replace('/', '.')
                .substringAfterLast('.')
                .substringAfterLast('$')
        else -> JVM_PRIMITIVE_DESCRIPTORS[component] ?: component.substringAfterLast('.').substringAfterLast('$')
    }
    return base + "[]".repeat(dims)
}

// Last dash followed by a version-like string: artifact-version[-classifier]
private val FILENAME_VERSION = Regex("-([0-9]+\\..*?)(-[a-zA-Z]+)?$")

internal fun extractJarPathFromUri(classpathUri: URI): Path? {
    val uriString = classpathUri.toString()
    if (!uriString.startsWith(JAR_FILE_PREFIX)) return null

    // Parse the inner file: URI so percent-encoded characters (e.g. %20) and Windows drive URIs decode cleanly.
    val fileUriPart = uriString.removePrefix("jar:").substringBefore("!")
    return try {
        Path.of(URI.create(fileUriPart))
    } catch (e: IllegalArgumentException) {
        logger.debug(e) { "Failed to parse JAR path from URI: $classpathUri" }
        null
    } catch (e: FileSystemNotFoundException) {
        logger.debug(e) { "Failed to parse JAR path from URI: $classpathUri" }
        null
    }
}

internal fun findAdjacentSourceJarPath(binaryJarPath: Path): Path? {
    val fileName = binaryJarPath.fileName.toString()
    if (!fileName.endsWith(".jar")) return null
    val sourceJarPath = binaryJarPath.parent?.resolve("${fileName.removeSuffix(".jar")}-sources.jar")
    return sourceJarPath?.takeIf { Files.exists(it) }
}

internal fun deriveMavenCoordinates(jarPath: Path): SourceNavigationService.MavenCoordinates? {
    val normalized = jarPath.normalize()
    val fileName = normalized.fileName?.toString() ?: return null
    val parts = normalized.map { it.toString() }
    val pairIndex = parts.zipWithNext().indexOfLast {
        it == ".m2" to "repository" || it == ".gradle" to "caches"
    }
    return if (pairIndex >= 0) {
        extractFromMavenPath(parts, pairIndex + 1, fileName)
    } else {
        extractFromFilename(fileName)
    }
}

@Suppress("ReturnCount")
private fun extractFromMavenPath(
    parts: List<String>,
    repoIndex: Int,
    fileName: String,
): SourceNavigationService.MavenCoordinates? {
    if (repoIndex + MIN_MAVEN_COORDINATE_PARTS >= parts.size) {
        return extractFromFilename(fileName)
    }
    val filenameCoords = extractFromFilename(fileName) ?: return null
    val version = filenameCoords.version
    val versionIndex = parts.indexOfLast { part -> part == version }
    if (versionIndex == -1) return extractFromFilename(fileName)

    val artifactIndex = versionIndex - 1
    val artifactId = parts.getOrNull(artifactIndex) ?: filenameCoords.artifactId

    var groupStartIndex = repoIndex + 1
    if (parts.getOrNull(groupStartIndex) == "modules-2" &&
        parts.getOrNull(groupStartIndex + 1)?.startsWith("files-") == true
    ) {
        groupStartIndex += 2
    }
    if (groupStartIndex >= artifactIndex) return filenameCoords

    val groupId = parts.subList(groupStartIndex, artifactIndex).joinToString(".")
    return if (groupId.isNotBlank() && artifactId.isNotBlank() && version.isNotBlank()) {
        SourceNavigationService.MavenCoordinates(groupId, artifactId, version)
    } else {
        null
    }
}

private fun extractFromFilename(fileName: String): SourceNavigationService.MavenCoordinates? {
    val baseName = fileName.removeSuffix(".jar")
    val match = FILENAME_VERSION.find(baseName) ?: return null
    val version = match.groupValues[1]
    val artifactId = baseName.substringBefore("-$version")
    return SourceNavigationService.MavenCoordinates(artifactId, artifactId, version)
}

internal fun findPatternInGroovyFile(sourcePath: Path, pattern: Regex): Int? {
    val content = runCatching { Files.readString(sourcePath, StandardCharsets.UTF_8) }.getOrNull() ?: return null
    return findPatternInGroovyLines(content.lines(), pattern)
}

internal fun buildGroovyInspectionResult(sourcePath: Path, lineNumber: Int): JavaSourceInspector.InspectionResult {
    val content = runCatching { Files.readString(sourcePath, StandardCharsets.UTF_8) }.getOrNull()
    val doc = content?.let { DocExtractor.extractDocumentationAtLine(it, lineNumber) }
        ?: com.github.albertocavalcante.gvy.gls.documentation.Documentation.EMPTY
    return JavaSourceInspector.InspectionResult(lineNumber, doc)
}

private fun findPatternInGroovyLines(lines: List<String>, pattern: Regex): Int? {
    var inBlockComment = false
    for ((index, line) in lines.withIndex()) {
        val stripped = stripCommentsFromLine(line, inBlockComment)
        inBlockComment = stripped.inBlockComment
        val text = stripped.text
        if (text != null && pattern.containsMatchIn(text)) {
            return index + 1
        }
    }
    return null
}

private data class StrippedLine(val text: String?, val inBlockComment: Boolean)

private fun stripCommentsFromLine(line: String, startsInBlockComment: Boolean): StrippedLine {
    var inBlockComment = startsInBlockComment
    var text = line

    if (inBlockComment) {
        val end = text.indexOf("*/")
        if (end == -1) return StrippedLine(text = null, inBlockComment = true)
        text = text.substring(end + 2)
        inBlockComment = false
    }

    text = stripBlockComments(text) { inBlockComment = it }
    val uncommented = text.takeUnless { it.trimStart().startsWith("//") }
    return StrippedLine(text = uncommented, inBlockComment = inBlockComment)
}

private inline fun stripBlockComments(text: String, setBlockCommentState: (Boolean) -> Unit): String {
    var result = text
    while (true) {
        val start = result.indexOf("/*")
        if (start < 0) break

        val end = result.indexOf("*/", start + 2)
        result = if (end >= 0) {
            result.removeRange(start, end + 2)
        } else {
            setBlockCommentState(true)
            result.substring(0, start)
        }
    }
    return result
}
