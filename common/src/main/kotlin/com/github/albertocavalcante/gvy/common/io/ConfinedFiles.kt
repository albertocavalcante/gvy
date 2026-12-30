// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.common.io

import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * Canonical workspace-confinement and bounded non-symlink file-read helpers.
 *
 * Every path check resolves [root] to its canonical real path, rejects symlinks along every
 * intermediate and final component, rejects traversal escaping [root], and verifies the nearest
 * existing ancestor against [root]. Bounded reads reject symlinks, directories, and oversized
 * files without loading unbounded content into memory.
 */
object ConfinedFiles {

    private const val STRIPPED_ON_WINDOWS = ". "

    /**
     * Resolves [relativeOrChild] inside [root], returning the canonical confined path or `null` if
     * [root] is not an existing directory, [relativeOrChild] escapes or equals [root], or any
     * traversed component is a symbolic link or resolves outside [root].
     */
    fun resolveConfined(root: Path, relativeOrChild: Path): Path? {
        if (root.fileSystem != relativeOrChild.fileSystem) return null
        val canonicalRoot = try {
            root.toRealPath().takeIf { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
        } catch (_: IOException) {
            null
        }
        return canonicalRoot?.let { resolvedRoot ->
            extractRelative(root, resolvedRoot, relativeOrChild)
                ?.let { relative -> walkWithoutSymlinks(resolvedRoot, relative) }
                ?.takeIf { target -> isNearestAncestorConfined(resolvedRoot, target) }
        }
    }

    /**
     * Resolves [relativePath] against [root] using [root]'s file system, returning `null` if
     * [relativePath] is empty, invalid, escapes [root], or traverses a symbolic link.
     */
    fun resolveConfined(root: Path, relativePath: String): Path? {
        if (relativePath.isEmpty()) return null
        val candidate = try {
            root.fileSystem.getPath(relativePath)
        } catch (_: InvalidPathException) {
            null
        }
        return candidate?.let { resolveConfined(root, it) }
    }

    /**
     * Returns `true` iff [path] is confined inside [root] without traversing symbolic links and
     * refers to an existing regular (non-symlink) file.
     */
    fun isConfinedRegularFile(root: Path, path: Path): Boolean {
        val resolved = resolveConfined(root, path) ?: return false
        return try {
            Files.readAttributes(resolved, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).isRegularFile
        } catch (_: IOException) {
            false
        }
    }

    /**
     * Returns `true` iff [path] is confined inside [root] without traversing symbolic links and
     * refers to an existing regular (non-symlink) directory.
     */
    fun isConfinedDirectory(root: Path, path: Path): Boolean {
        val resolved = resolveConfined(root, path) ?: return false
        return try {
            Files.readAttributes(resolved, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).isDirectory
        } catch (_: IOException) {
            false
        }
    }

    /**
     * Reads at most [maxBytes] bytes from [path] without following symbolic links.
     *
     * Returns `null` if [path] does not exist, is not a regular file (including symbolic links and
     * directories), or exceeds [maxBytes] either before or during streaming. Propagates
     * [IOException] for unreadable files and other I/O failures so callers can distinguish
     * transient read errors from rejected inputs.
     */
    @Throws(IOException::class)
    fun readBoundedBytes(path: Path, maxBytes: Long): ByteArray? {
        require(maxBytes in 0L until Int.MAX_VALUE) {
            "maxBytes must be in 0..${Int.MAX_VALUE - 1}, got $maxBytes"
        }
        val attrs = readNoFollowAttributes(path)
        if (attrs == null || !attrs.isRegularFile || attrs.size() > maxBytes) {
            return null
        }
        val limit = maxBytes.toInt()
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
            input.readNBytes(limit + 1)
        }
        return bytes.takeIf { it.size <= limit }
    }

    /**
     * Reads at most [maxBytes] bytes from [path] without following symbolic links and decodes them
     * as UTF-8. Returns `null` under the same rejection conditions as [readBoundedBytes].
     */
    @Throws(IOException::class)
    fun readBoundedUtf8(path: Path, maxBytes: Long): String? =
        readBoundedBytes(path, maxBytes)?.toString(Charsets.UTF_8)

    private fun extractRelative(root: Path, canonicalRoot: Path, relativeOrChild: Path): Path? {
        val rootAbs = root.toAbsolutePath()
        val rootNormalized = rootAbs.normalize()
        return when {
            !relativeOrChild.isAbsolute -> relativeOrChild
            relativeOrChild.startsWith(canonicalRoot) -> canonicalRoot.relativize(relativeOrChild)
            relativeOrChild.startsWith(rootNormalized) -> rootNormalized.relativize(relativeOrChild)
            relativeOrChild.startsWith(rootAbs) -> rootAbs.relativize(relativeOrChild)
            else -> null
        }
    }

    private fun walkWithoutSymlinks(canonicalRoot: Path, relative: Path): Path? {
        var cursor = canonicalRoot
        for (segment in relative) {
            val name = segment.toString()
            cursor = stepSegment(canonicalRoot, cursor, segment, name) ?: return null
        }
        return cursor.takeIf { it != canonicalRoot && it.startsWith(canonicalRoot) }
    }

    private fun stepSegment(canonicalRoot: Path, cursor: Path, segment: Path, name: String): Path? = when {
        name.isEmpty() || name == "." -> cursor
        name == ".." -> cursor.parent?.takeIf { it.startsWith(canonicalRoot) }
        name.last() in STRIPPED_ON_WINDOWS -> null
        else -> cursor.resolve(segment).takeUnless { Files.isSymbolicLink(it) }
    }

    private fun isNearestAncestorConfined(canonicalRoot: Path, target: Path): Boolean {
        var ancestor: Path? = target
        while (ancestor != null && ancestor != canonicalRoot && !Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) {
            ancestor = ancestor.parent
        }
        val existing = ancestor ?: return false
        return try {
            existing.toRealPath().startsWith(canonicalRoot)
        } catch (_: IOException) {
            false
        }
    }

    @Throws(IOException::class)
    private fun readNoFollowAttributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }
}
