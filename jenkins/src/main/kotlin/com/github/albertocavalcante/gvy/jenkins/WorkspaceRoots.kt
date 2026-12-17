// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import com.github.albertocavalcante.gvy.concurrent.SharedValue
import java.nio.file.Path

/**
 * The workspace folders that [JenkinsFileDetector] matches patterns containing `/` against. A client can open several
 * folders in one session; a file is matched relative to the innermost folder that contains it.
 *
 * The folders are fixed for the instance, so each one's real path is resolved once and kept. Real paths are consulted
 * only when no folder contains the file's plain path, so a folder reached through a symbolic link still matches.
 */
class WorkspaceRoots(roots: Collection<Path>) {
    private val roots: List<Root> = roots
        .map { it.toAbsolutePath().normalize() }
        .distinct()
        .sortedByDescending { it.nameCount }
        .map(::Root)

    /**
     * [file] (absolute and normalized) relative to the innermost folder that contains it, or null when no folder
     * does, or when [file] is a folder itself.
     */
    fun relativePath(file: Path): Path? {
        if (roots.isEmpty()) return null
        val plainRoot = roots.firstOrNull { file.startsWith(it.path) }
        if (plainRoot != null) return relativeOrNull(plainRoot.path, file)
        return relativeToRealRoot(file)
    }

    /** The slow path: real paths on both sides. An unsaved file keeps its own name under its parent's real path. */
    private fun relativeToRealRoot(file: Path): Path? {
        val realFile = file.parent?.let(::realPathOrNull)?.resolve(file.fileName) ?: realPathOrNull(file)
        val realRoot = realFile?.let { candidate ->
            roots.mapNotNull { it.realPath() }
                .filter { candidate.startsWith(it) }
                .maxByOrNull { it.nameCount }
        }
        if (realFile == null || realRoot == null) return null
        return relativeOrNull(realRoot, realFile)
    }

    private class Root(val path: Path) {
        private val cachedRealPath = SharedValue<Path?>(null)

        /**
         * Resolved on first use and kept once found; a folder that does not exist yet is retried next time. Two
         * threads may both resolve it first; they store the same path.
         */
        fun realPath(): Path? = cachedRealPath.value ?: realPathOrNull(path)?.also(cachedRealPath::set)
    }

    companion object {
        /** No workspace: patterns containing `/` never match. */
        val NONE = WorkspaceRoots(emptyList())

        /** The single folder [root], or [NONE] when it is null. */
        fun of(root: Path?): WorkspaceRoots = if (root == null) NONE else WorkspaceRoots(listOf(root))

        private fun relativeOrNull(root: Path, path: Path): Path? =
            root.relativize(path).takeIf { it.toString().isNotEmpty() }

        private fun realPathOrNull(path: Path): Path? = runCatching { path.toRealPath() }.getOrNull()
    }
}
