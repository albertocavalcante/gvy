// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import java.io.IOException
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

private const val READ_BUFFER_SIZE = 4096

/** Filesystem metadata stamp identifying an unchanged regular file. */
internal data class SourceFileStamp(
    val fileKey: Any?,
    val created: FileTime,
    val modified: FileTime,
    val size: Long,
) {
    companion object {
        fun of(attrs: BasicFileAttributes): SourceFileStamp = SourceFileStamp(
            fileKey = attrs.fileKey(),
            created = attrs.creationTime(),
            modified = attrs.lastModifiedTime(),
            size = attrs.size(),
        )
    }
}

/** Pre-extracted interactive names tied to the line-comment ranges stripped before scanning. */
internal class CachedInteractiveNames(
    val comments: List<IntRange>,
    val names: InteractiveNames,
)

/**
 * Detached stat-keyed metadata for a closed workspace source. Never retains raw source text.
 */
internal class CachedSourceStat(
    val stamp: SourceFileStamp,
    val digest: String,
    val sourceChars: Int,
    val names: CachedInteractiveNames? = null,
) {
    fun withNames(cached: CachedInteractiveNames): CachedSourceStat =
        CachedSourceStat(stamp, digest, sourceChars, cached)
}

/**
 * Bounded LRU cache of closed-file stat stamps to avoid re-reading, re-hashing, and re-scanning
 * unchanged files on every keystroke. Callers must hold the enclosing [InteractiveSourceFacts] lock.
 */
internal class InteractiveSourceStatCache(private val maxEntries: Int = MAX_STAT_ENTRIES) {
    private val entries = object : LinkedHashMap<Path, CachedSourceStat>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Path, CachedSourceStat>): Boolean =
            size > maxEntries
    }

    fun get(path: Path, stamp: SourceFileStamp): CachedSourceStat? =
        entries[path]?.takeIf { it.stamp == stamp }

    fun put(path: Path, entry: CachedSourceStat) {
        entries[path] = entry
    }

    fun evict(path: Path) {
        entries.remove(path)
    }

    fun rememberNames(path: Path, stamp: SourceFileStamp, cachedNames: CachedInteractiveNames) {
        if (cachedNames.names.weight > MAX_NAMES_WEIGHT) return
        val existing = entries[path] ?: return
        if (existing.stamp == stamp) {
            entries[path] = existing.withNames(cachedNames)
        }
    }

    fun clear() {
        entries.clear()
    }

    private companion object {
        const val INITIAL_CAPACITY = 16
        const val LOAD_FACTOR = 0.75f
        const val MAX_STAT_ENTRIES = 1_024
        const val MAX_NAMES_WEIGHT = 65_536
    }
}

/** Stat [path] without following symlinks; returns null if missing, throws if not a regular file. */
internal fun readRegularFileAttributes(path: Path): BasicFileAttributes? {
    val attrs = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        // A listed file already missing at selection time remains eligible for normal missing-file handling.
        return null
    }
    if (!attrs.isRegularFile) throw IOException("Expected a regular source file")
    return attrs
}

/** Read a regular file already statted into [attrs], enforcing [limit] UTF-16 chars and TOCTOU safety. */
internal fun readWithinAttributes(
    path: Path,
    attrs: BasicFileAttributes,
    limit: Long,
    checkCancelled: () -> Unit,
): String? {
    val input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)
    val text = InputStreamReader(input, Charsets.UTF_8.newDecoder()).use { reader ->
        // Bytes bound the initial UTF-16 capacity for valid UTF-8. Keep reading to the actual
        // character limit even if the source grows between the stat and the first read.
        val capacity = minOf(attrs.size(), limit, READ_BUFFER_SIZE.toLong()).coerceAtLeast(1).toInt()
        val result = StringBuilder(capacity)
        val buffer = CharArray(capacity)
        var remaining = limit
        while (remaining > 0) {
            checkCancelled()
            val count = reader.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) return@use result.toString()
            result.append(buffer, 0, count)
            remaining -= count
        }
        if (reader.read() == -1) result.toString() else null
    }
    if (text != null && !sameRegularFile(path, attrs)) throw IOException("Source changed during selection")
    return text
}
