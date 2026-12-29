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
 *   the innermost workspace folder that contains it ([WorkspaceRoots]). The default `vars` glob matches
 *   `<folder>/vars/x.groovy` but not `<folder>/test/vars/x.groovy`. A leading `./` is ignored. A `**` segment also
 *   matches no folders, so the `vars` glob prefixed with a `**` segment matches a `vars` folder at any depth, the
 *   workspace folder included; a `**` segment inside braces gets no such variant. Without a workspace folder, or for
 *   a file outside every folder, these patterns never match.
 * - **Absolute** (starting with `/` or a drive such as `C:/`): the file's absolute path.
 *
 * A pattern containing `*` or `?` is a glob in the [FileSystems.getDefault] syntax; any other pattern is compared
 * literally. `docs/user/jenkins.md` lists examples of each shape.
 */
class JenkinsFileDetector(patterns: List<String> = JenkinsConfiguration.DEFAULT_FILE_PATTERNS) {
    /** File-name and absolute patterns: decided from the file's own path, without a workspace folder. */
    private val directPatterns = mutableListOf<PathMatcher>()

    /** Patterns matched against the path relative to a workspace folder. */
    private val workspaceRelativePatterns = mutableListOf<PathMatcher>()

    init {
        patterns.forEach(::addPattern)
    }

    /**
     * Whether [uri] is a Jenkins pipeline file.
     *
     * @param workspaceRoots the folders that patterns containing `/` are matched against. Pass [WorkspaceRoots.NONE]
     * only when the caller has no workspace; those patterns then never match, while file-name patterns still do.
     */
    fun isJenkinsFile(uri: URI, workspaceRoots: WorkspaceRoots): Boolean {
        if (directPatterns.isEmpty() && workspaceRelativePatterns.isEmpty()) return false
        val path = UriPathConverter.toPath(uri)?.toAbsolutePath()?.normalize() ?: return false

        // The cheap patterns first: the relative path may need real-path lookups for a file outside every folder.
        return directPatterns.any { it.matches(path) } || matchesUnderWorkspace(path, workspaceRoots)
    }

    private fun matchesUnderWorkspace(path: Path, workspaceRoots: WorkspaceRoots): Boolean {
        if (workspaceRelativePatterns.isEmpty()) return false
        val relativePath = workspaceRoots.relativePath(path) ?: return false
        return workspaceRelativePatterns.any { it.matches(relativePath) }
    }

    private fun addPattern(pattern: String) {
        if (pattern.length > MAX_PATTERN_LENGTH) {
            logger.warn {
                "Ignoring Jenkins file pattern exceeding $MAX_PATTERN_LENGTH characters (length=${pattern.length})"
            }
            return
        }
        val isGlob = pattern.contains('*') || pattern.contains('?')
        when {
            !pattern.contains('/') -> directPatterns += fileNameMatcher(pattern, isGlob)
            isAbsolutePattern(pattern) -> directPatterns += absoluteMatcher(pattern, isGlob)
            else -> workspaceRelativePatterns += relativeMatcher(withoutCurrentFolderPrefix(pattern), isGlob)
        }
    }

    private fun fileNameMatcher(pattern: String, isGlob: Boolean): PathMatcher {
        val nameMatcher = if (isGlob) {
            GlobMatcher(listOf(pattern))
        } else {
            PathMatcher { fileName -> fileName.toString() == pattern }
        }
        return PathMatcher { path -> path.fileName?.let(nameMatcher::matches) == true }
    }

    private fun absoluteMatcher(pattern: String, isGlob: Boolean): PathMatcher {
        if (isGlob) return GlobMatcher(withOptionalRecursiveSegments(pattern))
        val expected = runCatching { Path.of(pattern).toAbsolutePath().normalize() }.getOrNull()
        return PathMatcher { path -> expected != null && path == expected }
    }

    private fun relativeMatcher(pattern: String, isGlob: Boolean): PathMatcher = if (isGlob) {
        GlobMatcher(withOptionalRecursiveSegments(pattern))
    } else {
        // Compared segment by segment, so the file path's own separator (`\` on Windows) does not matter.
        val segments = pattern.split('/').filter { it.isNotEmpty() }
        PathMatcher { path -> path.map { it.toString() } == segments }
    }

    private fun interface PathMatcher {
        fun matches(path: Path): Boolean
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

        override fun matches(path: Path): Boolean = matchers.any { it.matches(path) }
    }

    private companion object {
        private val logger = KotlinLogging.logger {}
        private const val CURRENT_FOLDER_PREFIX = "./"
        private const val RECURSIVE_SEGMENT = "**/"
        private const val MAX_PATTERN_LENGTH = 512
        private const val MAX_RECURSIVE_SEGMENTS = 4
        private val WINDOWS_DRIVE_PREFIX = Regex("^[A-Za-z]:/")

        fun isAbsolutePattern(pattern: String): Boolean =
            pattern.startsWith('/') || WINDOWS_DRIVE_PREFIX.containsMatchIn(pattern)

        /** `./ci/build.groovy` is `ci/build.groovy`: relative paths never start with the current folder. */
        fun withoutCurrentFolderPrefix(pattern: String): String {
            var relative = pattern
            while (relative.startsWith(CURRENT_FOLDER_PREFIX)) relative = relative.removePrefix(CURRENT_FOLDER_PREFIX)
            return relative
        }

        // Collapses redundant adjacent whole recursive segments without touching escaped segments like `foo\**/`.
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

        // [pattern], plus each variant with one or more whole `**/` segments removed: the JDK glob's `**/` needs at
        // least one folder, but `**/vars/*.groovy` should also match `vars/x.groovy` in the workspace folder. Only a
        // segment that starts the pattern or follows `/` counts, so `{a,**/b}` gets no variant.
        // Bounded to MAX_RECURSIVE_SEGMENTS (<= 2^4 = 16 variants) to prevent exponential O(2^N) DoS.
        fun withOptionalRecursiveSegments(pattern: String): List<String> {
            val normalized = collapseRecursiveSegments(pattern)
            val segments = countWholeRecursiveSegments(normalized)
            if (segments > MAX_RECURSIVE_SEGMENTS) {
                logger.warn {
                    "Ignoring Jenkins glob pattern with $segments recursive '**/' segments " +
                        "(max $MAX_RECURSIVE_SEGMENTS): $pattern"
                }
                return emptyList()
            }
            return expandOptionalRecursiveSegments(normalized, from = 0)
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
