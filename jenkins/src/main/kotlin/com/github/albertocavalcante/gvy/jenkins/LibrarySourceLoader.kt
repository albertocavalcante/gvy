// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import com.github.albertocavalcante.gvy.concurrent.SharedValue
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.jar.JarFile

/**
 * Extracts source JARs of Jenkins shared libraries for compilation and navigation.
 * Only completed roots are published. Extraction and retirement are serialized per loader.
 *
 * Superseded roots stay on disk until [close] or an explicit [clearExtractedSources] so
 * that callers already holding a root can continue to read it.
 *
 * TODO(#2859): retire workspace managers after in-flight users release their source roots.
 * Until that lifecycle is available, the shutdown hook also releases unclosed loaders.
 */
class LibrarySourceLoader internal constructor(
    private val limits: Limits,
    private val afterSourceExtracted: (Path) -> Unit = {},
) : Closeable {
    constructor() : this(Limits())

    internal data class Limits(
        val maxArchiveBytes: Long = DEFAULT_MAX_ARCHIVE_BYTES,
        val maxEntries: Int = DEFAULT_MAX_ENTRIES,
        val maxEntryBytes: Long = DEFAULT_MAX_ENTRY_BYTES,
        val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    ) {
        init {
            require(maxArchiveBytes > 0 && maxEntries > 0 && maxEntryBytes > 0 && maxTotalBytes > 0)
        }
    }

    private val logger = KotlinLogging.logger {}
    private var extractionDir: Path? = null
    private val monitor = Any()
    private val publishedByLibrary = linkedMapOf<LibraryKey, PublishedSource>()
    private val publishedRoots = SharedValue<List<Path>>(emptyList())
    private var closed = false
    private var shutdownHookRegistered = false
    private val shutdownHook = Thread({ close() }, "jenkins-library-sources-cleanup")

    // The configured path identifies a logical input, including when it becomes missing or a symlink changes.
    private data class LibraryKey(val name: String, val configuredPath: Path)

    // A cheap, ordinary file-revision stamp, not a content digest. A writer preserving all these
    // attributes can evade change detection. TODO(#1953): use verified content identity from the resolver.
    private data class SourceArtifact(
        val path: Path,
        val fileKey: Any?,
        val size: Long,
        val modifiedAt: FileTime,
    )

    private data class PublishedSource(val artifact: SourceArtifact, val root: Path)

    /**
     * Extracts source files from a configured library. Distinct source JARs never share a
     * destination, even if their configured library names overlap.
     */
    fun extractSources(library: SharedLibrary): Path? {
        val sourcesJar = library.sourcesJar ?: return null
        val configuredPath = parseSourcesPath(sourcesJar) ?: return null
        return synchronized(monitor) {
            if (closed) return@synchronized null
            val dir = ensureExtractionDir() ?: return@synchronized null
            if (resolveConfined(dir, library.name) == null) {
                logger.warn {
                    "Refusing shared library name that is not a relative path inside the extraction directory"
                }
                null
            } else {
                extractCurrent(LibraryKey(library.name, configuredPath))
            }
        }
    }

    /** Called under [monitor]; lazily creates the extraction root and registers the cleanup hook on first use. */
    private fun ensureExtractionDir(): Path? {
        extractionDir?.let { return it }
        val dir = try {
            Files.createTempDirectory(EXTRACTION_DIRECTORY_PREFIX)
        } catch (e: IOException) {
            logger.error(e) { "Failed to create library source extraction directory" }
            return null
        }
        try {
            Runtime.getRuntime().addShutdownHook(shutdownHook)
            shutdownHookRegistered = true
        } catch (e: IllegalStateException) {
            deleteExtraction(dir)
            throw e
        } catch (e: SecurityException) {
            deleteExtraction(dir)
            throw e
        }
        extractionDir = dir
        return dir
    }

    private fun parseSourcesPath(sourcesJar: String): Path? = try {
        // Real-path resolution below must see original symlink and parent segments.
        Path.of(sourcesJar).toAbsolutePath()
    } catch (e: InvalidPathException) {
        logger.warn(e) { "Invalid sources JAR path: $sourcesJar" }
        null
    }

    private fun observeArtifact(configuredPath: Path): SourceArtifact? = try {
        val path = configuredPath.toRealPath()
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (attributes.isRegularFile) {
            SourceArtifact(path, attributes.fileKey(), attributes.size(), attributes.lastModifiedTime())
        } else {
            null
        }
    } catch (e: IOException) {
        logger.debug(e) { "Sources JAR not available: $configuredPath" }
        null
    }

    /** Called under [monitor]; a changed or unavailable input must not retain its old published root. */
    private fun extractCurrent(key: LibraryKey): Path? {
        // Withdraw every missing root before observing or rejecting the next source artifact.
        retirePurgedRoots()
        val artifact = observeArtifact(key.configuredPath)
        val current = publishedByLibrary[key]
        if (artifact == null) {
            // Losing one configured alias does not invalidate another alias of an unchanged artifact.
            val staleArtifact = current?.artifact?.takeIf { observeArtifact(it.path) != it }
            val retired = publishedByLibrary.entries.removeAll { (library, published) ->
                library == key || published.artifact == staleArtifact
            }
            if (retired) publishRoots()
            return null
        }

        if (current?.artifact == artifact && Files.isDirectory(current.root, NOFOLLOW_LINKS)) return current.root

        // All aliases of this canonical artifact become stale together when its stamp changes or its root disappears.
        val retired = publishedByLibrary.entries.removeAll { (library, published) ->
            val samePath = published.artifact.path == artifact.path
            val stale = published.artifact != artifact || !Files.isDirectory(published.root, NOFOLLOW_LINKS)
            library == key || (samePath && stale)
        }
        if (retired) publishRoots()

        val shared = publishedByLibrary.values.firstOrNull { it.artifact == artifact }
        val completed = shared ?: performExtraction(key, artifact)?.let { PublishedSource(artifact, it) }
        if (completed != null) {
            publishedByLibrary[key] = completed
            publishRoots()
        }
        return completed?.root
    }

    private fun publishRoots() {
        publishedRoots.set(publishedByLibrary.values.map { it.root }.distinct())
    }

    private fun performExtraction(key: LibraryKey, artifact: SourceArtifact): Path? {
        if (artifact.size > limits.maxArchiveBytes) {
            logger.warn { "Shared library '${key.name}' source archive exceeds the compressed size limit" }
            return null
        }

        val targetDir = try {
            allocatePrivateDirectory()
        } catch (e: IOException) {
            logger.error(e) { "Failed to allocate extraction directory for library '${key.name}'" }
            return null
        }

        var completed = false
        return try {
            extractJarContents(artifact.path, targetDir)
            if (observeArtifact(key.configuredPath) != artifact) {
                throw IOException("Source JAR changed during extraction")
            }
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("Source extraction interrupted")
            }
            logger.info { "Extracted sources for library '${key.name}' to $targetDir" }
            completed = true
            targetDir
        } catch (e: IOException) {
            logger.error(e) { "Failed to extract sources for library '${key.name}'" }
            null
        } catch (e: SecurityException) {
            // JarFile verifies signed entries while their bytes are read.
            logger.error(e) { "Failed to verify source archive for library '${key.name}'" }
            null
        } catch (e: IllegalArgumentException) {
            // ZIP entry-name decoding can reject malformed encoded names.
            logger.error(e) { "Invalid source archive for library '${key.name}'" }
            null
        } finally {
            if (!completed) deleteExtraction(targetDir)
        }
    }

    /** Called under [monitor]; reports whether the whole extraction directory is definitively absent. */
    private fun retirePurgedRoots(): Boolean {
        val dir = extractionDir ?: return false
        if (!Files.notExists(dir, NOFOLLOW_LINKS)) return false
        publishedByLibrary.clear()
        publishRoots()
        return true
    }

    private fun allocatePrivateDirectory(): Path {
        // The OS can purge temporary directories while a language server remains alive. Allocate a fresh
        // private root with the JDK's temporary-directory permissions instead of recreating its old name.
        if (retirePurgedRoots() || extractionDir == null) {
            extractionDir = Files.createTempDirectory(EXTRACTION_DIRECTORY_PREFIX)
        }
        val dir = checkNotNull(extractionDir)
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) {
            throw IOException("Source extraction directory is not a regular directory")
        }
        return Files.createTempDirectory(dir, "artifact-")
    }

    /** Bounds all archive entries and actual expanded source bytes. Unsafe paths are ignored. */
    private fun extractJarContents(jarPath: Path, targetDir: Path) {
        JarFile(jarPath.toFile()).use { jar ->
            if (jar.size() > limits.maxEntries) {
                throw IOException("Source JAR exceeds the entry count limit")
            }

            var totalBytes = 0L
            val sources = jar.entries().asSequence().filter { !it.isDirectory && isSourceFile(it.name) }
            for (entry in sources) {
                val targetFile = resolveConfined(targetDir, entry.name)
                if (targetFile == null) {
                    logger.warn { "Ignoring source JAR entry outside the extraction directory: ${entry.name}" }
                    continue
                }

                Files.createDirectories(targetFile.parent)
                val remaining = minOf(limits.maxEntryBytes, limits.maxTotalBytes - totalBytes)
                totalBytes += jar.getInputStream(entry).use { input -> copyBounded(input, targetFile, remaining) }
                afterSourceExtracted(targetFile)
            }
        }
    }

    private fun copyBounded(input: InputStream, targetFile: Path, limit: Long): Long {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var written = 0L
        // Normalized paths from different archive entries must never overwrite each other.
        Files.newOutputStream(targetFile, CREATE_NEW, WRITE).use { output ->
            while (true) {
                if (Thread.currentThread().isInterrupted) {
                    throw InterruptedIOException("Source extraction interrupted")
                }
                val count = input.read(buffer)
                if (count < 0) break
                if (count > limit - written) {
                    throw IOException("Source JAR exceeds the expanded source byte limit")
                }
                output.write(buffer, 0, count)
                written += count
            }
        }
        return written
    }

    /** A snapshot of completed roots only, even while another extraction is in progress. */
    fun getExtractedSourceRoots(): List<Path> = publishedRoots.value.toList()

    /** Clears all extracted sources. Callers must release previously returned roots before clearing. */
    fun clearExtractedSources() {
        synchronized(monitor) {
            if (closed) return
            publishedByLibrary.clear()
            publishRoots()
            extractionDir?.let { deleteExtraction(it, keepDirectory = true) }
        }
    }

    /** Releases all roots. Callers must release their readers before closing the loader. */
    override fun close() {
        val shouldUnregister = synchronized(monitor) {
            if (closed) return
            closed = true
            publishedByLibrary.clear()
            publishRoots()
            extractionDir?.let { deleteExtraction(it) }
            val registered = shutdownHookRegistered
            shutdownHookRegistered = false
            registered
        }

        if (shouldUnregister) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook)
            } catch (_: IllegalStateException) {
                // A shutdown already in progress owns its registered hooks.
            }
        }
    }

    private fun deleteExtraction(directory: Path, keepDirectory: Boolean = false) {
        if (!Files.exists(directory, NOFOLLOW_LINKS)) return
        try {
            Files.walk(directory).use { stream ->
                stream.filter { !keepDirectory || it != directory }
                    .sorted(Comparator.reverseOrder())
                    .forEach { Files.deleteIfExists(it) }
            }
        } catch (e: IOException) {
            logger.warn(e) { "Failed to clean up library source extraction directory" }
        } catch (e: UncheckedIOException) {
            logger.warn(e) { "Failed to clean up library source extraction directory" }
        }
    }

    companion object {
        private const val EXTRACTION_DIRECTORY_PREFIX = "jenkins-lib-sources"
        private const val MIB = 1024L * 1024
        private const val DEFAULT_MAX_ARCHIVE_BYTES = 64 * MIB
        private const val DEFAULT_MAX_ENTRIES = 20_000
        private const val DEFAULT_MAX_ENTRY_BYTES = 8 * MIB
        private const val DEFAULT_MAX_TOTAL_BYTES = 128 * MIB
        private val SOURCE_EXTENSIONS = listOf(".groovy", ".java")

        private fun isSourceFile(name: String): Boolean = SOURCE_EXTENSIONS.any { name.endsWith(it, ignoreCase = true) }
    }
}
