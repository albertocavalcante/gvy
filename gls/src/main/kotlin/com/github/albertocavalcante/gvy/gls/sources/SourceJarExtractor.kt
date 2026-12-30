// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import com.github.albertocavalcante.gvy.common.cache.ThreadSafeLRUCache
import com.github.albertocavalcante.gvy.common.io.AtomicFileOps
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Extracts and indexes source files from source JARs.
 *
 * Provides mapping from class names to actual source file locations,
 * enabling go-to-definition to navigate to source code rather than
 * just showing "binary definition".
 */
class SourceJarExtractor(
    private val extractionDir: Path = getDefaultExtractionDir(),
    private val maxEntryBytes: Long = DEFAULT_MAX_ENTRY_BYTES,
    private val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    maxCachedJars: Int = DEFAULT_MAX_CACHED_JARS,
    maxCachedClasses: Int = DEFAULT_MAX_CACHED_CLASSES,
) {

    private val logger = KotlinLogging.logger {}

    // Bounded cache: normalized sourceJarPath -> Map<className, extractedSourcePath>
    private val extractionCache = ThreadSafeLRUCache<Path, Map<String, Path>>(maxCachedJars)

    // Fixed striped locks to serialize concurrent extraction of the same archive without unbounded growth
    private val jarLocks = Array(LOCK_STRIPES) { Any() }

    // Bounded cache: className -> extractedSourcePath (quick lookup)
    private val classToSourceCache = ThreadSafeLRUCache<String, Path>(maxCachedClasses)

    companion object {
        private val SUPPORTED_SOURCE_EXTENSIONS = setOf("java", "groovy")
        private const val COPY_BUFFER_SIZE = 8192
        private const val PATH_HASH_BYTES = 4
        private const val LOCK_STRIPES = 64
        const val DEFAULT_MAX_ENTRY_BYTES: Long = 10L * 1024 * 1024
        const val DEFAULT_MAX_TOTAL_BYTES: Long = 100L * 1024 * 1024
        const val DEFAULT_MAX_ENTRIES: Int = 10_000
        const val DEFAULT_MAX_CACHED_JARS: Int = 256
        const val DEFAULT_MAX_CACHED_CLASSES: Int = 50_000

        fun getDefaultExtractionDir(): Path {
            val home = System.getProperty("user.home")
            return Path.of(home, ".gls", "cache", "extracted-sources")
        }
    }

    /**
     * Extract a source JAR and index its contents.
     *
     * @param sourceJarPath Path to the source JAR
     * @return Map of fully qualified class names to extracted source file paths
     */
    fun extractAndIndex(sourceJarPath: Path): Map<String, Path> {
        val normalizedJar = sourceJarPath.toAbsolutePath().normalize()
        extractionCache.get(normalizedJar)?.let { return it }

        val jarLock = jarLocks[(normalizedJar.hashCode() and Int.MAX_VALUE) % jarLocks.size]
        return synchronized(jarLock) {
            extractionCache.get(normalizedJar)?.let { return@synchronized it }
            extractJarLocked(normalizedJar)
        }
    }

    private fun extractJarLocked(sourceJarPath: Path): Map<String, Path> {
        if (!Files.exists(sourceJarPath)) {
            logger.warn { "Source JAR not found: $sourceJarPath" }
            return emptyMap()
        }

        val outputDir = extractionDir.resolve(outputDirName(sourceJarPath))
        Files.createDirectories(outputDir)
        val normalizedOutputDir = outputDir.normalize()

        return try {
            val classToSource = extractEntries(sourceJarPath, normalizedOutputDir)
            logger.info { "Extracted ${classToSource.size} source files from $sourceJarPath" }
            val immutableResult = classToSource.toMap()
            extractionCache.put(sourceJarPath, immutableResult)
            immutableResult.forEach { (className, path) -> classToSourceCache.put(className, path) }
            immutableResult
        } catch (e: Exception) {
            logger.error(e) { "Failed to extract source JAR: $sourceJarPath" }
            emptyMap()
        }
    }

    private fun extractEntries(sourceJarPath: Path, normalizedOutputDir: Path): MutableMap<String, Path> {
        val classToSource = mutableMapOf<String, Path>()
        var totalBytesExtracted = 0L
        var extractedEntryCount = 0

        ZipFile(sourceJarPath.toFile()).use { zip ->
            val sourceEntries = zip.entries().asSequence()
                .filter { !it.isDirectory }
                .filter { it.name.substringAfterLast('.', "") in SUPPORTED_SOURCE_EXTENSIONS }

            for (entry in sourceEntries) {
                val remainingBudget = maxTotalBytes - totalBytesExtracted
                if (extractedEntryCount >= maxEntries || remainingBudget <= 0) {
                    logger.warn {
                        "Reached extraction limit (entries=$extractedEntryCount/$maxEntries, " +
                            "bytes=$totalBytesExtracted/$maxTotalBytes) for source JAR: $sourceJarPath"
                    }
                    break
                }

                val extracted =
                    extractSingleEntry(zip, entry, normalizedOutputDir, minOf(maxEntryBytes, remainingBudget))
                if (extracted != null) {
                    totalBytesExtracted += extracted.bytesWritten
                    extractedEntryCount++
                    classToSource[extracted.className] = extracted.outputPath
                }
            }
        }
        return classToSource
    }

    private data class ExtractedEntry(val className: String, val outputPath: Path, val bytesWritten: Long)

    private fun extractSingleEntry(
        zip: ZipFile,
        entry: ZipEntry,
        normalizedOutputDir: Path,
        entryLimit: Long,
    ): ExtractedEntry? {
        val outputPath = resolveSafeOutputPath(normalizedOutputDir, entry) ?: return null
        val bytesWritten = extractEntryBounded(zip, entry, outputPath, entryLimit) ?: return null
        val extension = entry.name.substringAfterLast('.', "")
        val className = entry.name.removeSuffix(".$extension").replace('/', '.')
        logger.debug { "Extracted: $className -> $outputPath" }
        return ExtractedEntry(className, outputPath, bytesWritten)
    }

    private fun resolveSafeOutputPath(normalizedOutputDir: Path, entry: ZipEntry): Path? {
        val outputPath = normalizedOutputDir.resolve(entry.name).normalize()
        if (!outputPath.startsWith(normalizedOutputDir)) {
            logger.warn { "Zip Slip attempt detected in source JAR: ${entry.name}" }
            return null
        }
        return outputPath
    }

    private fun extractEntryBounded(zip: ZipFile, entry: ZipEntry, outputPath: Path, entryLimit: Long): Long? {
        val parentDir = outputPath.parent ?: return null
        Files.createDirectories(parentDir)
        val tempFile = Files.createTempFile(parentDir, ".extract-", ".tmp")
        var moved = false
        try {
            val written = zip.getInputStream(entry).use { input ->
                copyBounded(input, tempFile, entryLimit)
            }
            if (written == null) {
                logger.warn { "Skipping oversized source JAR entry (${entry.name}) exceeding $entryLimit bytes" }
                return null
            }
            moveReplacing(tempFile, outputPath)
            moved = true
            return written
        } finally {
            if (!moved) {
                Files.deleteIfExists(tempFile)
            }
        }
    }

    private fun copyBounded(input: InputStream, destination: Path, maxBytes: Long): Long? {
        var total = 0L
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        Files.newOutputStream(destination).use { output ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                total += read
                if (total > maxBytes) {
                    return null
                }
                output.write(buffer, 0, read)
            }
        }
        return total
    }

    private fun moveReplacing(source: Path, target: Path) {
        AtomicFileOps.moveAtomicallyWithFallback(source, target)
    }

    private fun outputDirName(sourceJarPath: Path): String {
        val stem = sourceJarPath.fileName.toString().removeSuffix("-sources.jar")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(sourceJarPath.toString().toByteArray(Charsets.UTF_8))
        val suffix = HexFormat.of().formatHex(digest, 0, PATH_HASH_BYTES)
        return "$stem-$suffix"
    }

    /**
     * Find the extracted source file for a class name.
     *
     * @param className Fully qualified class name (e.g., "org.jenkinsci.plugins.workflow.steps.Step")
     * @return Path to extracted source file, or null if not found
     */
    fun findSourceForClass(className: String): Path? {
        // Check quick cache first
        classToSourceCache.get(className)?.let { return it }

        // Handle inner classes - strip inner class part for source file lookup
        val outerClassName = className.substringBefore('$')
        classToSourceCache.get(outerClassName)?.let { return it }

        return null
    }

    /**
     * Get statistics about extracted sources.
     */
    fun getStatistics(): Map<String, Any> = mapOf(
        "extractedJars" to extractionCache.size(),
        "indexedClasses" to classToSourceCache.size(),
        "extractionDir" to extractionDir.toString(),
    )

    /**
     * Clear all caches and optionally delete extracted files.
     */
    fun clearCache(deleteFiles: Boolean = false) {
        if (deleteFiles && Files.exists(extractionDir)) {
            Files.walk(extractionDir).use { stream ->
                stream.sorted(Comparator.reverseOrder())
                    .map(Path::toFile)
                    .forEach(File::delete)
            }
        }

        extractionCache.clear()
        classToSourceCache.clear()
        logger.info { "Cleared source extraction cache" }
    }
}
