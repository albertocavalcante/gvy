// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gdsl

import com.github.albertocavalcante.gvy.common.io.ConfinedFiles
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Result of loading a GDSL file.
 */
data class GdslLoadResult(val path: String, val content: String? = null, val error: String? = null) {
    val isSuccess: Boolean get() = content != null
    val isFailure: Boolean get() = error != null
}

/**
 * Result of loading multiple GDSL files.
 */
data class GdslLoadResults(val successful: List<GdslLoadResult>, val failed: List<GdslLoadResult>)

/**
 * Loads GDSL (Groovy Domain Specific Language) files for Jenkins pipeline metadata.
 */
class GdslLoader internal constructor(private val maxWalkEntries: Int) {
    constructor() : this(MAX_GLOB_WALK_ENTRIES)

    private val logger = KotlinLogging.logger {}

    private data class WalkResult(val matches: List<Path>, val truncated: Boolean)

    /**
     * Loads a single GDSL file from the given path.
     */
    @Suppress("TooGenericExceptionCaught")
    fun loadGdslFile(pathString: String): GdslLoadResult = try {
        val path = Paths.get(pathString)
        val refusal = refusalReason(path)
        if (refusal != null) {
            logger.debug { "Not loading GDSL file: $refusal" }
            GdslLoadResult(pathString, error = "$refusal: $pathString")
        } else {
            readGdslContent(path, pathString)
        }
    } catch (e: Exception) {
        logger.warn(e) { "Failed to load GDSL file: $pathString" }
        GdslLoadResult(pathString, error = "Error loading file: ${e.message}")
    }

    private fun readGdslContent(path: Path, pathString: String): GdslLoadResult {
        val content = ConfinedFiles.readBoundedUtf8(path, GdslExecutor.MAX_SOURCE_SIZE.toLong())
        return if (content == null) {
            val reason = "File is not a regular file or is larger than ${GdslExecutor.MAX_SOURCE_SIZE} bytes"
            logger.debug { "Not loading GDSL file: $reason" }
            GdslLoadResult(pathString, error = "$reason: $pathString")
        } else {
            logger.info { "Loaded GDSL file: $pathString (${content.length} characters)" }
            GdslLoadResult(pathString, content = content)
        }
    }

    /**
     * Why [path] is not read, or null to read it. Uses [LinkOption.NOFOLLOW_LINKS] so symbolic
     * links are rejected and oversized files are refused before streaming.
     */
    private fun refusalReason(path: Path): String? {
        val attrs = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            null
        }
        return when {
            attrs == null -> "File not found"
            !attrs.isRegularFile -> "Not a regular file"
            attrs.size() > GdslExecutor.MAX_SOURCE_SIZE -> "File is larger than ${GdslExecutor.MAX_SOURCE_SIZE} bytes"
            else -> null
        }
    }

    /**
     * Loads multiple GDSL files from the given paths.
     */
    fun loadAllGdslFiles(paths: List<String>): GdslLoadResults {
        val results = paths.map { loadGdslFile(it) }
        return GdslLoadResults(
            successful = results.filter { it.isSuccess },
            failed = results.filter { it.isFailure },
        )
    }

    /**
     * Loads GDSL files supporting relative paths, explicit absolute paths, and glob patterns.
     *
     * Relative paths and relative globs are confined to [workspaceRoot] without following symbolic
     * links. Explicit absolute paths are loaded as configured (still rejecting symbolic links and
     * oversized files). Existing literal regular files are matched before glob expansion so paths
     * containing glob metacharacters (such as `[1]`) still load. Overlapping patterns that resolve
     * to the same canonical file are loaded once. When a pattern matches no files, is rejected, or
     * hits the walk entry limit, a failure entry is returned for the original pattern so callers
     * still surface a warning.
     */
    fun loadGdslFilesWithGlob(patterns: List<String>, workspaceRoot: Path): GdslLoadResults {
        val seenCanonical = LinkedHashSet<Path>()
        val results = patterns.flatMap { pattern ->
            loadPattern(pattern, workspaceRoot, seenCanonical)
        }
        return GdslLoadResults(
            successful = results.filter { it.isSuccess },
            failed = results.filter { it.isFailure },
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private fun loadPattern(
        pattern: String,
        workspaceRoot: Path,
        seenCanonical: MutableSet<Path>,
    ): List<GdslLoadResult> = try {
        when {
            pattern.isBlank() -> listOf(GdslLoadResult(pattern, error = "File not found: $pattern"))
            isAbsolutePattern(pattern) -> loadAbsolutePattern(pattern, seenCanonical)
            else -> loadRelativePattern(pattern, workspaceRoot, seenCanonical)
        }
    } catch (e: Exception) {
        logger.warn(e) { "Failed to expand GDSL pattern: $pattern" }
        listOf(GdslLoadResult(pattern, error = "Failed to expand GDSL pattern '$pattern': ${e.message}"))
    }

    private fun loadAbsolutePattern(pattern: String, seenCanonical: MutableSet<Path>): List<GdslLoadResult> {
        if (!hasGlobSyntax(pattern) || canonicalRegularFile(pattern) != null) {
            return loadFileOnce(pattern, seenCanonical)
        }
        val split = splitAbsoluteGlob(pattern)
        val canonicalBase = split?.first?.let(::pathOrNull)?.let(::canonicalDirectory)
        return if (split != null && canonicalBase != null) {
            matchGlobUnder(canonicalBase, split.second, pattern, seenCanonical)
        } else {
            listOf(GdslLoadResult(pattern, error = "No GDSL files matched pattern: $pattern"))
        }
    }

    private fun loadRelativePattern(
        pattern: String,
        workspaceRoot: Path,
        seenCanonical: MutableSet<Path>,
    ): List<GdslLoadResult> {
        val confined = ConfinedFiles.resolveConfined(workspaceRoot, pattern)
        return when {
            confined != null && Files.isRegularFile(confined, LinkOption.NOFOLLOW_LINKS) ->
                loadFileOnce(confined.toString(), seenCanonical)
            hasGlobSyntax(pattern) -> loadRelativeGlob(pattern, workspaceRoot, seenCanonical)
            confined != null -> loadFileOnce(confined.toString(), seenCanonical)
            else -> listOf(
                GdslLoadResult(pattern, error = "GDSL path is outside workspace or traverses a symlink: $pattern"),
            )
        }
    }

    private fun loadRelativeGlob(
        pattern: String,
        workspaceRoot: Path,
        seenCanonical: MutableSet<Path>,
    ): List<GdslLoadResult> {
        val normalized = withoutCurrentFolderPrefix(pattern.replace('\\', '/'))
        if (hasParentTraversal(normalized)) {
            return listOf(GdslLoadResult(pattern, error = "GDSL pattern escapes workspace: $pattern"))
        }
        val canonicalRoot = canonicalDirectory(workspaceRoot)
            ?: return listOf(GdslLoadResult(pattern, error = "No GDSL files matched pattern: $pattern"))
        return matchGlobUnder(canonicalRoot, normalized, pattern, seenCanonical)
    }

    private fun matchGlobUnder(
        canonicalRoot: Path,
        relativeGlob: String,
        originalPattern: String,
        seenCanonical: MutableSet<Path>,
    ): List<GdslLoadResult> {
        val matchers = compileMatchers(canonicalRoot, relativeGlob)
        if (matchers.isEmpty()) {
            return listOf(GdslLoadResult(originalPattern, error = "Invalid GDSL glob pattern: $originalPattern"))
        }
        val walk = walkMatchingFiles(canonicalRoot, matchers)
        val loaded = walk.matches.flatMap { loadFileOnce(it.toString(), seenCanonical) }
        return when {
            walk.truncated -> {
                logger.warn {
                    "GDSL glob pattern '$originalPattern' exceeded walk limit ($maxWalkEntries entries); " +
                        "results may be incomplete"
                }
                val failure = GdslLoadResult(
                    originalPattern,
                    error = "GDSL glob walk truncated after $maxWalkEntries entries: $originalPattern",
                )
                loaded + failure
            }
            walk.matches.isEmpty() -> listOf(
                GdslLoadResult(originalPattern, error = "No GDSL files matched pattern: $originalPattern"),
            )
            else -> loaded
        }
    }

    private fun loadFileOnce(pathString: String, seenCanonical: MutableSet<Path>): List<GdslLoadResult> {
        val canonical = canonicalRegularFile(pathString)
        if (canonical != null && canonical in seenCanonical) {
            return emptyList()
        }
        val result = loadGdslFile(pathString)
        if (result.isSuccess && canonical != null) {
            seenCanonical.add(canonical)
        }
        return listOf(result)
    }

    private fun canonicalRegularFile(pathString: String): Path? {
        val path = pathOrNull(pathString) ?: return null
        return try {
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) path.toRealPath() else null
        } catch (_: IOException) {
            null
        }
    }

    private fun pathOrNull(pathString: String): Path? = try {
        Paths.get(pathString)
    } catch (_: InvalidPathException) {
        null
    }

    @Suppress("TooGenericExceptionCaught")
    private fun compileMatchers(root: Path, relativeGlob: String): List<PathMatcher> {
        if (relativeGlob.length > MAX_PATTERN_LENGTH) {
            logger.warn { "Ignoring GDSL glob pattern exceeding $MAX_PATTERN_LENGTH characters" }
            return emptyList()
        }
        val variants = withOptionalRecursiveSegments(relativeGlob)
        return variants.mapNotNull { variant ->
            try {
                root.fileSystem.getPathMatcher("glob:$variant")
            } catch (e: Exception) {
                logger.warn(e) { "Failed to compile GDSL glob pattern: $variant" }
                null
            }
        }
    }

    private fun walkMatchingFiles(canonicalRoot: Path, matchers: List<PathMatcher>): WalkResult {
        val matches = mutableListOf<Path>()
        var visited = 0
        var truncated = false
        val visitor = object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult = when {
                dir != canonicalRoot && attrs.isSymbolicLink -> FileVisitResult.SKIP_SUBTREE
                visited >= maxWalkEntries -> {
                    truncated = true
                    FileVisitResult.TERMINATE
                }
                else -> {
                    visited++
                    FileVisitResult.CONTINUE
                }
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (visited >= maxWalkEntries) {
                    truncated = true
                    return FileVisitResult.TERMINATE
                }
                visited++
                if (attrs.isRegularFile && !attrs.isSymbolicLink) {
                    val relative = canonicalRoot.relativize(file)
                    if (matchers.any { it.matches(relative) }) {
                        matches.add(file)
                    }
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
        }
        Files.walkFileTree(canonicalRoot, emptySet(), MAX_GLOB_WALK_DEPTH, visitor)
        matches.sortBy { canonicalRoot.relativize(it).toString().replace('\\', '/') }
        return WalkResult(matches = matches, truncated = truncated)
    }

    private fun canonicalDirectory(path: Path): Path? = try {
        path.toRealPath().takeIf { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
    } catch (_: IOException) {
        null
    }

    internal companion object {
        private const val CURRENT_FOLDER_PREFIX = "./"
        private const val RECURSIVE_SEGMENT = "**/"
        private const val MAX_PATTERN_LENGTH = 512
        private const val MAX_RECURSIVE_SEGMENTS = 4
        private const val MAX_GLOB_WALK_DEPTH = 32
        private const val MAX_GLOB_WALK_ENTRIES = 20_000
        private val WINDOWS_DRIVE_PREFIX = Regex("^[A-Za-z]:[/\\\\]")

        fun splitAbsoluteGlob(pattern: String): Pair<String, String>? {
            val normalized = pattern.replace('\\', '/')
            val segments = normalized.split('/')
            val firstGlobIndex = segments.indexOfFirst { hasGlobSyntax(it) }
            if (firstGlobIndex <= 0) return null
            val rawPrefix = segments.subList(0, firstGlobIndex).joinToString("/").ifEmpty { "/" }
            val prefix = if (rawPrefix.length == 2 && rawPrefix[0].isLetter() && rawPrefix[1] == ':') {
                "$rawPrefix/"
            } else {
                rawPrefix
            }
            val remainder = segments.subList(firstGlobIndex, segments.size).joinToString("/")
            return prefix to remainder
        }

        private fun hasGlobSyntax(pattern: String): Boolean =
            pattern.any { it == '*' || it == '?' || it == '[' || it == '{' }

        private fun isAbsolutePattern(pattern: String): Boolean =
            pattern.startsWith('/') || WINDOWS_DRIVE_PREFIX.containsMatchIn(pattern)

        private fun withoutCurrentFolderPrefix(pattern: String): String {
            var relative = pattern
            while (relative.startsWith(CURRENT_FOLDER_PREFIX)) {
                relative = relative.removePrefix(CURRENT_FOLDER_PREFIX)
            }
            return relative
        }

        private fun hasParentTraversal(pattern: String): Boolean = pattern.split('/').any { it == ".." }

        private fun withOptionalRecursiveSegments(pattern: String): List<String> {
            val normalized = collapseRecursiveSegments(pattern)
            val segments = countWholeRecursiveSegments(normalized)
            return if (segments > MAX_RECURSIVE_SEGMENTS) {
                emptyList()
            } else {
                expandOptionalRecursiveSegments(normalized, from = 0)
            }
        }

        private fun collapseRecursiveSegments(pattern: String): String {
            val segments = pattern.split('/')
            val collapsed = ArrayList<String>(segments.size)
            for (i in segments.indices) {
                val segment = segments[i]
                val isRecursiveDir = segment == "**" && i < segments.lastIndex
                if (isRecursiveDir && collapsed.lastOrNull() == "**") continue
                collapsed.add(segment)
            }
            return collapsed.joinToString("/")
        }

        private fun countWholeRecursiveSegments(pattern: String): Int {
            var count = 0
            var from = 0
            while (true) {
                val index = pattern.indexOf(RECURSIVE_SEGMENT, from)
                if (index < 0) return count
                if (index == 0 || pattern[index - 1] == '/') count++
                from = index + RECURSIVE_SEGMENT.length
            }
        }

        private fun expandOptionalRecursiveSegments(pattern: String, from: Int): List<String> {
            val index = pattern.indexOf(RECURSIVE_SEGMENT, from)
            if (index < 0) return listOf(pattern)

            val withSegment = expandOptionalRecursiveSegments(pattern, index + RECURSIVE_SEGMENT.length)
            val startsSegment = index == 0 || pattern[index - 1] == '/'
            if (!startsSegment) return withSegment

            val withoutSegment = pattern.removeRange(index, index + RECURSIVE_SEGMENT.length)
            return (withSegment + expandOptionalRecursiveSegments(withoutSegment, index)).distinct()
        }
    }
}
