// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.utils.ALWAYS_SKIPPED_DIRECTORIES
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.text.Normalizer
import java.util.Locale
import kotlin.io.path.extension

/**
 * Walks [root] for Groovy source files without failing the whole scan on vanished or unreadable entries,
 * aborting the whole workspace update (#1314). Directories in [ALWAYS_SKIPPED_DIRECTORIES] below [root] are not
 * entered, the rule watched-file events follow too (#1424). [beforeVisit] runs before each file is classified
 * (a test seam).
 */
internal fun collectGroovySources(root: Path, start: Path = root, beforeVisit: (Path) -> Unit = {}): List<Path> {
    // A walk does not follow links: a root that is itself a link is walked at the [start] its caller trusts, and
    // what it finds is spelled through the root (#1424).
    val found = mutableListOf<Path>()
    Files.walkFileTree(
        start,
        object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                if (dir != start && dir.fileName?.toString() in ALWAYS_SKIPPED_DIRECTORIES) {
                    FileVisitResult.SKIP_SUBTREE
                } else {
                    FileVisitResult.CONTINUE
                }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                beforeVisit(file)
                // The walk does not follow links: a symlinked source is a link whose target is a regular file.
                val regular = attrs.isRegularFile || (attrs.isSymbolicLink && Files.isRegularFile(file))
                if (regular && file.extension.equals("groovy", ignoreCase = true)) found.add(file)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                skipped(file, exc)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                exc?.let { skipped(dir, it) }
                return FileVisitResult.CONTINUE
            }
        },
    )
    return if (start == root) found else found.map { root.resolve(start.relativize(it)) }
}

/** The real path of [path], or null when it does not exist or cannot be resolved (a broken link). */
internal fun realPathOrNull(path: Path): Path? = try {
    path.toRealPath()
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}

private val scanLogger = KotlinLogging.logger {}

private fun skipped(entry: Path, exc: IOException) {
    if (exc is NoSuchFileException) {
        scanLogger.debug { "Skipped a source entry that vanished during the scan: $entry" }
    } else {
        scanLogger.warn { "Skipped an unreadable source entry: $entry (${exc.message})" }
    }
}

/** What one file-watch notification did to the source list: the sources it [added] and [removed]. */
data class SourceListChange(val added: List<Path>, val removed: List<Path>) {
    val changed: Boolean get() = added.isNotEmpty() || removed.isNotEmpty()

    companion object {
        val NONE = SourceListChange(emptyList(), emptyList())
    }
}

/**
 * Whether names under [root] compare case-insensitively, probed by flipping the case of the root's last segment
 * and asking whether that names the same directory. A segment with no letters cannot be probed, so the nearest
 * ancestor whose name has letters is probed instead (a workspace `/Users/a/2024`, #1424); a path with no letters
 * at all is treated as case-sensitive, as is any probe the file system refuses. Like the root's own segment, an
 * ancestor is looked up in its parent directory, so a probe can misjudge a root whose volume is mounted below it.
 */
internal fun probeCaseInsensitive(root: Path): Boolean {
    val (probed, flipped) = generateSequence(root) { it.parent }.firstNotNullOfOrNull { candidate ->
        val name = candidate.fileName?.toString() ?: return@firstNotNullOfOrNull null
        val flipped = name.map { if (it.isUpperCase()) it.lowercaseChar() else it.uppercaseChar() }.joinToString("")
        (candidate to flipped).takeUnless { flipped == name }
    } ?: return false
    val alias = probed.resolveSibling(flipped)
    return try {
        Files.exists(alias) && Files.isSameFile(probed, alias)
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

/**
 * How a path compares under its root: NFC-normalised when the root [foldsCase] or the platform [normalisesNames],
 * and lowercased with `Locale.ROOT` when it [foldsCase] (#1424, #1431).
 */
internal fun nameKey(text: String, foldsCase: Boolean, normalisesNames: Boolean): String {
    val normalised = if (foldsCase || normalisesNames) Normalizer.normalize(text, Normalizer.Form.NFC) else text
    return if (foldsCase) normalised.lowercase(Locale.ROOT) else normalised
}

/** macOS file systems (APFS, HFS+) ignore Unicode normalisation in names, even on case-sensitive volumes. */
internal val PLATFORM_NORMALISES_NAMES: Boolean =
    System.getProperty("os.name").orEmpty().startsWith("Mac", ignoreCase = true)
