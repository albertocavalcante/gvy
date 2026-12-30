// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.rename

import com.github.albertocavalcante.gvy.common.UriPathConverter
import com.github.albertocavalcante.gvy.concurrent.Counter
import com.github.albertocavalcante.gvy.concurrent.SharedValue
import com.github.albertocavalcante.gvy.gls.compilation.WorkspaceScanner
import com.github.albertocavalcante.gvy.gls.utils.ALWAYS_SKIPPED_DIRECTORIES
import java.io.IOException
import java.net.URI
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/**
 * Identity of the file at [path]: its real path, resolved through the nearest existing ancestor when the file
 * itself does not exist (an unsaved buffer), so `/tmp` and `/private/tmp` spellings agree either way.
 */
internal fun realKey(path: Path): Path = resolveReal(path.toAbsolutePath().normalize())

private fun resolveReal(absolute: Path): Path {
    val real = runCatching { absolute.toRealPath() }.getOrNull()
    val parent = absolute.parent
    val name = absolute.fileName
    return when {
        real != null -> real
        parent != null && name != null -> resolveReal(parent).resolve(name)
        else -> absolute
    }
}

private val scanner = WorkspaceScanner()

/**
 * Whether [path] can call project code: Groovy and Gradle sources and Jenkinsfiles (as the workspace scanner
 * knows them), `*.jenkinsfile` variants, and Java.
 */
internal fun isSourceFile(path: Path): Boolean {
    val name = path.fileName?.toString()?.lowercase() ?: return false
    return scanner.isGroovyFile(path) || name.endsWith(".java") || name.endsWith(".jenkinsfile")
}

/**
 * File identities for one check. Under a (real) workspace root a path's normalized form is its key, which costs
 * no filesystem calls; anything else is resolved to its real path, so `/tmp` and `/private/tmp` match.
 * A key under a root keeps any symlinked directory in it, so one file can have two keys; [SelfKey] settles that
 * for the document being renamed. With no [roots] (files opened without a folder) nothing is out of scope.
 */
internal class FileKeys(roots: List<Path>) {
    val rootKeys: List<Path> = roots.map(::realKey).distinct()

    fun of(path: Path): Path {
        val normalized = path.toAbsolutePath().normalize()
        return if (rootKeys.any(normalized::startsWith)) normalized else realKey(path)
    }

    fun of(uri: URI): Path? = UriPathConverter.toPath(uri)?.let(::of)

    /** Whether a file at [key] is part of the workspace: under a root, or anywhere when there is no root. */
    fun inScope(key: Path): Boolean = rootKeys.isEmpty() || rootKeys.any(key::startsWith)
}

/**
 * Recognizes the document at [uri] under any key it has in one check. Its key keeps an in-root symlinked directory
 * (see [FileKeys.of]) while the walk, which does not follow links, finds the real path, so a key with the
 * document's file name (or its real file name) is compared by real path. Only such keys cost a filesystem call;
 * a link to the document under an unrelated name still counts as another file.
 */
internal class SelfKey(keys: FileKeys, uri: URI) {
    private val path = UriPathConverter.toPath(uri)
    private val key = path?.let(keys::of)
    private val real = path?.let(::realKey)
    private val names = setOfNotNull(key?.fileName, real?.fileName)

    fun matches(other: Path): Boolean = when {
        key == null -> false
        other == key || other == real -> true
        other.fileName in names -> realKey(other) == real
        else -> false
    }
}

/** Where the workspace's files are, as lambdas because the layout changes while the server runs. */
internal class WorkspaceLayout(
    val sources: () -> List<Path>,
    val roots: () -> List<Path>,
    val sourceRoots: () -> List<Path> = { emptyList() },
)

/**
 * What a walk of the workspace roots found; [overflow] when there are too many files or entries to verify, and
 * [unreadable] the directories and files it could not read (whose contents are therefore unknown).
 * [directories] holds every directory it listed with its modification time: adding, removing or moving a file or
 * directory changes the parent's time, so a changed time means the walk is out of date.
 */
internal class Walked(
    val files: List<Path>,
    val overflow: Boolean,
    val unreadable: List<Path> = emptyList(),
    val directories: Map<Path, FileTime> = emptyMap(),
)

/** Build output directories: skipped only where they are build output, not where they are a package name. */
private val BUILD_OUTPUTS = setOf("build", "out", "target")

private val MODULE_FILES = listOf(
    "build.gradle",
    "build.gradle.kts",
    "settings.gradle",
    "settings.gradle.kts",
    "pom.xml",
    "build.xml",
)

/**
 * Whether [dir] directly holds Groovy or Java sources, which makes it a package that happens to be named like build
 * output (a flat repository's `build/` package) rather than build output. Sources only in a subpackage of such a
 * directory are still missed.
 */
private fun holdsSources(dir: Path): Boolean = runCatching {
    Files.newDirectoryStream(dir).use { children ->
        children.any { child ->
            val name = child.fileName.toString().lowercase()
            SOURCE_ENDINGS.any(name::endsWith) && Files.isRegularFile(child)
        }
    }
}.getOrDefault(false)

private val SOURCE_ENDINGS = listOf(".groovy", ".java", ".gvy", ".gy", ".gsh")

private fun hasFile(dir: Path, name: String) = Files.exists(dir.resolve(name))

/**
 * Walks [roots] for files that may call project code, without following symlinks (a link could loop, so files
 * reachable only through one are not checked). Nothing inside a source root
 * is skipped (`com/acme/build/` is a package). Outside source roots, `build`, `out` and `target` are skipped
 * only directly under a workspace root or a module root, and only when they hold no source files directly.
 */
internal fun walkWorkspace(
    roots: List<Path>,
    sourceRoots: List<Path>,
    maxFiles: Int,
    maxEntries: Int,
    active: () -> Unit,
): Walked {
    val files = LinkedHashSet<Path>()
    var entries = 0
    var overflow = false
    val unreadable = mutableListOf<Path>()
    val directories = LinkedHashMap<Path, FileTime>()
    val visitor = object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            if (isSkipped(dir)) return FileVisitResult.SKIP_SUBTREE
            directories[dir] = attrs.lastModifiedTime()
            return FileVisitResult.CONTINUE
        }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            active()
            if (isSourceFile(file)) files.add(file)
            overflow = overflow || files.size > maxFiles || ++entries > maxEntries
            return if (overflow) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
            if (mayHideSources(file)) unreadable.add(file)
            return FileVisitResult.CONTINUE
        }

        /**
         * Whether a path the walk could not read may be or hold a source file. A directory that cannot be opened
         * never reaches [preVisitDirectory]. Only one that is always skipped (`node_modules/`, `.git/`...) is
         * ignored: `build/`, `out/` and `target/` are skipped only when they hold no sources, which cannot be
         * checked here, so an unreadable one refuses rather than guesses. A path whose kind cannot be read counts.
         */
        private fun mayHideSources(path: Path): Boolean = when {
            Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) -> !isAlwaysSkipped(path)
            Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) -> isSourceFile(path)
            else -> true
        }

        private fun isModuleOrWorkspaceRoot(dir: Path) = dir in roots || MODULE_FILES.any { hasFile(dir, it) }

        private fun isAlwaysSkipped(dir: Path): Boolean = dir !in roots && sourceRoots.none(dir::startsWith) &&
            dir.fileName?.toString() in ALWAYS_SKIPPED_DIRECTORIES

        private fun isSkipped(dir: Path): Boolean {
            val name = dir.fileName?.toString() ?: return false
            return when {
                dir in roots || sourceRoots.any(dir::startsWith) -> false
                isAlwaysSkipped(dir) -> true
                name in BUILD_OUTPUTS -> isModuleOrWorkspaceRoot(dir.parent) && !holdsSources(dir)
                else -> false
            }
        }
    }
    for (root in roots) {
        if (!overflow) Files.walkFileTree(root, visitor)
    }
    return Walked(files.toList(), overflow, unreadable, directories)
}

/**
 * Remembers the last walk of the workspace roots, because the walk is the expensive part of a rename check and
 * prepareRename fires on every F2. A result is reused only while all of these hold:
 * - it is younger than [ttlMillis] (a backstop);
 * - no [invalidate] happened since it started (the workspace service calls it on any watched-file event);
 * - every directory the walk listed still exists with the modification time it had. Creating, deleting or moving a
 *   file changes its parent directory's time, so this needs no file watcher. A directory modified less than
 *   [RECENT_MILLIS] before the walk started, or later, is never trusted, because coarse filesystem timestamps cannot
 *   order it against the walk's listing.
 *
 * What stays unseen for up to [ttlMillis] is an in-place edit of a file the walk already knew, whose content the
 * scan reads from disk or from the open buffer anyway. Open buffers are never cached.
 *
 * One walk runs at a time (single flight). A miss while a walk is in flight blocks its caller's thread (an IO thread:
 * rename checks run on Dispatchers.IO), even after the caller's request is cancelled, until that walk ends. It is then
 * served that walk's result when the result is fresh for it, and otherwise walks itself; a walk that throws, such as
 * one whose request was cancelled, stores nothing and the next waiter walks itself. [invalidate] never waits for a
 * walk.
 */
internal class WorkspaceWalkCache(
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Entry(
        val key: Any,
        val at: Long,
        val generation: Long,
        val walked: Walked,
    )

    private val entry = SharedValue<Entry?>(null)
    private val generation = Counter()
    private val walkCounter = Counter()

    /** Held for the whole of a walk and its store, so walks never overlap. */
    private val walking = Any()

    /** How many walks actually ran. */
    val walks: Int get() = walkCounter.value.toInt()

    /** How many times the cache was invalidated. */
    val invalidations: Int get() = generation.value.toInt()

    fun get(key: Any, walk: () -> Walked): Walked {
        val seen = entry.value
        seen?.takeIf { isFresh(it, key) }?.let { return it.walked }
        return synchronized(walking) {
            // A walk that ended while this caller waited is served instead of repeated; the entry already judged
            // stale outside is not checked again.
            entry.value?.takeIf { it !== seen && isFresh(it, key) }?.let { return it.walked }
            // The generation is read before the walk and stored with it: an invalidation that lands at any later
            // point, even between the walk and the store, makes this entry stale on its first read. The time is read
            // before the walk too, so a directory changed in the tick in which the walk listed it is never trusted.
            val before = generation.value
            val at = clock()
            val walked = walk()
            walkCounter.increment()
            // Walks never overlap, so the entry this replaces is null or from an earlier walk, whose generation is
            // never newer than [before]: a plain set cannot replace a fresher entry.
            entry.set(Entry(key, at, before, walked))
            walked
        }
    }

    fun invalidate() {
        generation.increment()
        entry.set(null)
    }

    private fun isFresh(entry: Entry, key: Any): Boolean = entry.key == key &&
        entry.generation == generation.value &&
        clock() - entry.at < ttlMillis &&
        directoriesUnchanged(entry)

    private fun directoriesUnchanged(entry: Entry): Boolean = entry.walked.directories.all { (dir, time) ->
        time.toMillis() < entry.at - RECENT_MILLIS &&
            runCatching { Files.getLastModifiedTime(dir) }.getOrNull() == time
    }

    companion object {
        const val DEFAULT_TTL_MILLIS = 30_000L
        const val RECENT_MILLIS = 2_000L
    }
}

/** The files a cross-file check must read, keyed by [FileKeys.of]; [overflow] when there are too many to verify. */
internal data class CandidateFiles(
    val files: Map<Path, Path>,
    val overflow: Boolean,
    val unreadable: List<Path> = emptyList(),
)

/**
 * Merges every source of candidates: the workspace's known sources, indexed documents and open buffers in scope,
 * and the files a walk found on disk.
 */
internal class CandidateCollector(private val keys: FileKeys, private val maxFiles: Int) {
    private val files = LinkedHashMap<Path, Path>()

    fun collect(sources: Map<Path, Path>, documents: Collection<URI>, walked: Walked): CandidateFiles {
        sources.forEach { (key, path) -> files.putIfAbsent(key, path) }
        for (uri in documents) {
            val path = UriPathConverter.toPath(uri)?.takeIf(::isSourceFile) ?: continue
            keys.of(path).takeIf(keys::inScope)?.let { files.putIfAbsent(it, path) }
        }
        walked.files.forEach { files.putIfAbsent(it, it) }
        return CandidateFiles(files, walked.overflow || files.size > maxFiles, walked.unreadable)
    }
}
