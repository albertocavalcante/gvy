// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import com.github.albertocavalcante.gvy.common.UriPathConverter
import io.github.oshai.kotlinlogging.KotlinLogging
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Path

/**
 * Detects Jenkins pipeline files from the configured `jenkins.filePatterns`.
 *
 * Patterns use `/` as the directory separator on every platform. How a pattern matches depends on its shape:
 *
 * - **No `/`** (`Jenkinsfile`, `Jenkinsfile.*`, `*.jenkinsfile`): the file name, at any depth, inside or outside the
 *   workspace.
 * - **Relative with `/`** (`ci/build.groovy`, or the default glob for `vars` scripts): the file's path relative to
 *   the workspace root. The default `vars` glob matches `<root>/vars/x.groovy` but not `<root>/test/vars/x.groovy`.
 *   A `**` segment also matches no directories, so the `vars` glob prefixed with a `**` segment matches a `vars`
 *   directory at any depth, the root included. Without a workspace root, or for a file outside it, these patterns
 *   never match.
 * - **Absolute** (starting with `/` or a drive such as `C:/`): the file's absolute path.
 *
 * A pattern containing `*` or `?` is a glob in the [FileSystems.getDefault] syntax; any other pattern is compared
 * literally. `docs/user/jenkins.md` lists examples of each shape.
 */
class JenkinsFileDetector(patterns: List<String> = JenkinsConfiguration.DEFAULT_FILE_PATTERNS) {
    private val compiledPatterns: List<CompiledPattern> = patterns.map(::compilePattern)
    private val hasWorkspaceRelativePatterns = compiledPatterns.any { it is CompiledPattern.WorkspaceRelative }

    /**
     * Whether [uri] is a Jenkins pipeline file.
     *
     * @param workspaceRoot the root that relative patterns containing `/` are matched against. Pass null only when
     * the caller has no workspace; those patterns then never match, while file-name patterns still do.
     */
    fun isJenkinsFile(uri: URI, workspaceRoot: Path?): Boolean {
        if (compiledPatterns.isEmpty()) return false
        val path = UriPathConverter.toPath(uri)?.toAbsolutePath()?.normalize() ?: return false

        val relativePath = if (hasWorkspaceRelativePatterns && workspaceRoot != null) {
            pathUnderRoot(path, workspaceRoot)
        } else {
            null
        }
        return compiledPatterns.any { pattern ->
            when (pattern) {
                is CompiledPattern.FileName -> pattern.matcher.matches(path.fileName)
                is CompiledPattern.Absolute -> pattern.matcher.matches(path)
                is CompiledPattern.WorkspaceRelative -> relativePath != null && pattern.matcher.matches(relativePath)
            }
        }
    }

    private sealed interface CompiledPattern {
        val matcher: PathMatcher

        class FileName(override val matcher: PathMatcher) : CompiledPattern
        class WorkspaceRelative(override val matcher: PathMatcher) : CompiledPattern
        class Absolute(override val matcher: PathMatcher) : CompiledPattern
    }

    private fun compilePattern(pattern: String): CompiledPattern {
        val isGlob = pattern.contains('*') || pattern.contains('?')
        return when {
            !pattern.contains('/') -> CompiledPattern.FileName(fileNameMatcher(pattern, isGlob))
            isAbsolutePattern(pattern) -> CompiledPattern.Absolute(absoluteMatcher(pattern, isGlob))
            else -> CompiledPattern.WorkspaceRelative(pathMatcher(pattern, isGlob))
        }
    }

    private fun fileNameMatcher(pattern: String, isGlob: Boolean): PathMatcher = if (isGlob) {
        GlobMatcher(listOf(pattern))
    } else {
        PathMatcher { fileName -> fileName?.toString() == pattern }
    }

    private fun absoluteMatcher(pattern: String, isGlob: Boolean): PathMatcher {
        if (isGlob) return GlobMatcher(withOptionalRecursiveSegments(pattern))
        val expected = runCatching { Path.of(pattern).toAbsolutePath().normalize() }.getOrNull()
        return PathMatcher { path -> expected != null && path == expected }
    }

    private fun pathMatcher(pattern: String, isGlob: Boolean): PathMatcher = if (isGlob) {
        GlobMatcher(withOptionalRecursiveSegments(pattern))
    } else {
        // Compared segment by segment, so the file path's own separator (`\` on Windows) does not matter.
        val segments = pattern.split('/').filter { it.isNotEmpty() }
        PathMatcher { path -> path != null && path.map { it.toString() } == segments }
    }

    private fun interface PathMatcher {
        fun matches(path: Path?): Boolean
    }

    /** Matches when any of [globs] matches; an invalid glob is logged once and never matches. */
    private class GlobMatcher(globs: List<String>) : PathMatcher {
        @Suppress("TooGenericExceptionCaught")
        private val matchers = globs.mapNotNull { glob ->
            try {
                FileSystems.getDefault().getPathMatcher("glob:$glob")
            } catch (e: Exception) {
                logger.warn(e) { "Failed to compile glob pattern: $glob" }
                null
            }
        }

        override fun matches(path: Path?): Boolean = path != null && matchers.any { it.matches(path) }
    }

    private companion object {
        private val logger = KotlinLogging.logger {}
        private const val RECURSIVE_SEGMENT = "**/"
        private val WINDOWS_DRIVE_PREFIX = Regex("^[A-Za-z]:/")

        fun isAbsolutePattern(pattern: String): Boolean =
            pattern.startsWith('/') || WINDOWS_DRIVE_PREFIX.containsMatchIn(pattern)

        // [pattern], plus each variant with one or more whole `**/` segments removed: the JDK glob's `**/` needs at
        // least one directory, but `**/vars/*.groovy` should also match `vars/x.groovy` at the workspace root.
        fun withOptionalRecursiveSegments(pattern: String, from: Int = 0): List<String> {
            val index = pattern.indexOf(RECURSIVE_SEGMENT, from)
            if (index < 0) return listOf(pattern)

            val withSegment = withOptionalRecursiveSegments(pattern, index + RECURSIVE_SEGMENT.length)
            val startsSegment = index == 0 || pattern[index - 1] == '/'
            if (!startsSegment) return withSegment

            val withoutSegment = pattern.removeRange(index, index + RECURSIVE_SEGMENT.length)
            return (withSegment + withOptionalRecursiveSegments(withoutSegment, index)).distinct()
        }

        /**
         * [path] relative to [workspaceRoot], or null when it is outside the root or is the root itself. The plain
         * paths are compared first; real paths on both sides are the fallback, so a root reached through a symbolic
         * link still matches. An unsaved file keeps its own name under its parent's real path.
         */
        fun pathUnderRoot(path: Path, workspaceRoot: Path): Path? {
            val root = workspaceRoot.toAbsolutePath().normalize()
            if (path.startsWith(root)) return relativeOrNull(root, path)

            val realRoot = realPathOrNull(root)
            val realFile = path.parent?.let(::realPathOrNull)?.resolve(path.fileName) ?: realPathOrNull(path)
            if (realRoot == null || realFile == null || !realFile.startsWith(realRoot)) return null
            return relativeOrNull(realRoot, realFile)
        }

        private fun relativeOrNull(root: Path, path: Path): Path? =
            root.relativize(path).takeIf { it.toString().isNotEmpty() }

        private fun realPathOrNull(path: Path): Path? = runCatching { path.toRealPath() }.getOrNull()
    }
}
