// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import com.github.albertocavalcante.gvy.common.cache.ThreadSafeLRUCache
import com.github.albertocavalcante.gvy.common.io.AtomicFileOps
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

internal const val DEFAULT_MAX_EXTRACTED_SOURCE_BYTES: Long = 16L * 1024 * 1024
private const val EXTRACT_BUFFER_SIZE: Int = 8 * 1024

internal fun resolveSafeSourceOutputPath(baseDir: Path, relativeJavaPath: String): Path? {
    if (relativeJavaPath.isBlank() || relativeJavaPath.startsWith("/") || relativeJavaPath.contains('\\')) {
        return null
    }
    val normalizedBase = baseDir.toAbsolutePath().normalize()
    val resolved = normalizedBase.resolve(relativeJavaPath).normalize()
    if (!resolved.startsWith(normalizedBase) || resolved == normalizedBase) {
        return null
    }
    return resolved
}

private fun copyBoundedToStream(input: InputStream, output: OutputStream, maxBytes: Long): Boolean {
    var totalBytes = 0L
    val buffer = ByteArray(EXTRACT_BUFFER_SIZE)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) return true
        totalBytes += read
        if (totalBytes > maxBytes) return false
        output.write(buffer, 0, read)
    }
}

private fun moveAtomicallyWithFallback(source: Path, target: Path) {
    AtomicFileOps.moveAtomicallyWithFallback(source, target)
}

internal fun copyBoundedAtomically(input: InputStream, outputPath: Path, maxBytes: Long): Boolean {
    require(maxBytes > 0L) { "maxBytes must be positive, got $maxBytes" }
    val parent = outputPath.parent ?: return false
    Files.createDirectories(parent)
    val tempFile = Files.createTempFile(parent, ".extract-", ".tmp")
    var moved = false
    try {
        val withinLimit = Files.newOutputStream(tempFile).use { output ->
            copyBoundedToStream(input, output, maxBytes)
        }
        if (!withinLimit) return false
        moveAtomicallyWithFallback(tempFile, outputPath)
        moved = true
        return true
    } finally {
        if (!moved) {
            Files.deleteIfExists(tempFile)
        }
    }
}

internal fun deleteDirectoryTree(root: Path) {
    Files.walk(root).use { stream ->
        stream
            .sorted(Comparator.reverseOrder())
            .forEach { Files.deleteIfExists(it) }
    }
}

/**
 * Resolves source code for JDK classes from $JAVA_HOME/lib/src.zip.
 *
 * Handles jrt: URIs which represent classes in the Java runtime:
 * - jrt:/java.base/java/util/Date.class -> java.util.Date
 * - jrt:/java.base/java/text/SimpleDateFormat.class -> java.text.SimpleDateFormat
 *
 * Extracts source files lazily (per-class) to ~/.gls/cache/jdk-sources/
 */
class JdkSourceResolver(
    private val jdkSourceDir: Path = getDefaultJdkSourceDir(),
    private val javaSourceInspector: JavaSourceInspector = JavaSourceInspector(),
    private val maxEntryBytes: Long = DEFAULT_MAX_EXTRACTED_SOURCE_BYTES,
    private val srcZipLocator: (() -> Path?)? = null,
    maxCachedClasses: Int = DEFAULT_MAX_CACHED_CLASSES,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val logger = KotlinLogging.logger {}

    // Thread-safe bounded cache: className -> extracted source path
    private val extractedSourceCache = ThreadSafeLRUCache<String, Path>(maxCachedClasses)

    // Fixed striped locks so concurrent per-class extractions serialize without unbounded lock growth
    private val extractionLocks = Array(LOCK_STRIPES) { Any() }

    companion object {
        private const val LOCK_STRIPES = 64
        const val DEFAULT_MAX_CACHED_CLASSES: Int = 4_096

        fun getDefaultJdkSourceDir(): Path {
            val home = System.getProperty("user.home")
            return Path.of(home, ".gls", "cache", "jdk-sources")
        }
    }

    /**
     * Resolve JDK source for a class referenced by a jrt: URI.
     *
     * @param jrtUri The jrt: URI (e.g., jrt:/java.base/java/util/Date.class)
     * @param className The fully qualified class name
     * @return SourceNavigator.SourceResult indicating success or failure
     */
    @Suppress("ReturnCount") // Multiple validation checks require early returns
    suspend fun resolveJdkSource(jrtUri: URI, className: String): SourceNavigator.SourceResult =
        withContext(ioDispatcher) {
            logger.debug { "Resolving JDK source for: $className from $jrtUri" }

            // Check cache first (thread-safe via ThreadSafeLRUCache)
            extractedSourceCache.get(className)?.let { cachedPath ->
                if (Files.exists(cachedPath)) {
                    logger.debug { "Found cached JDK source for: $className" }
                    val inspection = javaSourceInspector.inspectClass(cachedPath, className)
                    return@withContext SourceNavigator.SourceResult.SourceLocation(
                        uri = cachedPath.toUri(),
                        className = className,
                        lineNumber = inspection?.lineNumber,
                        documentation = inspection?.documentation,
                    )
                } else {
                    // Remove stale cache entry if file was deleted
                    extractedSourceCache.remove(className)
                    logger.debug { "Removed stale cache entry for: $className" }
                }
            }

            // Locate src.zip
            val srcZip = findSrcZip() ?: return@withContext SourceNavigator.SourceResult.BinaryOnly(
                uri = jrtUri,
                className = className,
                reason = "JDK src.zip not found. Set JAVA_HOME or use a JDK (not JRE).",
            )

            // Parse jrt: URI to get module and class path
            val (moduleName, classPath) = parseJrtUri(jrtUri)
                ?: return@withContext SourceNavigator.SourceResult.BinaryOnly(
                    uri = jrtUri,
                    className = className,
                    reason = "Could not parse jrt: URI: $jrtUri",
                )

            // Extract source file
            val extractedPath = extractSourceFromZip(srcZip, moduleName, classPath, className)
                ?: return@withContext SourceNavigator.SourceResult.BinaryOnly(
                    uri = jrtUri,
                    className = className,
                    reason = "Source for $className not found in src.zip",
                )

            // Cache and return
            extractedSourceCache.put(className, extractedPath)
            logger.info { "Extracted JDK source: $className -> $extractedPath" }

            // Inspect the source to get line number and documentation
            val inspection = javaSourceInspector.inspectClass(extractedPath, className)

            SourceNavigator.SourceResult.SourceLocation(
                uri = extractedPath.toUri(),
                className = className,
                lineNumber = inspection?.lineNumber,
                documentation = inspection?.documentation,
            )
        }

    /**
     * Find src.zip in the JDK installation.
     *
     * Search order:
     * 1. $JAVA_HOME/lib/src.zip (Java 9+)
     * 2. $JAVA_HOME/src.zip (Java 8)
     * 3. System property java.home (current JVM)
     */
    @Suppress("ReturnCount") // Multiple path checks require early returns
    fun findSrcZip(): Path? {
        if (srcZipLocator != null) {
            return srcZipLocator.invoke()
        }

        // Try JAVA_HOME environment variable
        val javaHome = System.getenv("JAVA_HOME")
        if (javaHome != null) {
            val srcZipModern = Path.of(javaHome, "lib", "src.zip")
            if (Files.exists(srcZipModern)) {
                logger.debug { "Found src.zip at: $srcZipModern" }
                return srcZipModern
            }

            val srcZipLegacy = Path.of(javaHome, "src.zip")
            if (Files.exists(srcZipLegacy)) {
                logger.debug { "Found src.zip at: $srcZipLegacy" }
                return srcZipLegacy
            }
        }

        // Try current JVM's java.home
        val javaHomeProp = System.getProperty("java.home")
        if (javaHomeProp != null) {
            // java.home points to JRE, parent is JDK
            val jdkHome = Path.of(javaHomeProp).parent
            if (jdkHome != null) {
                val srcZip = jdkHome.resolve("lib").resolve("src.zip")
                if (Files.exists(srcZip)) {
                    logger.debug { "Found src.zip at: $srcZip" }
                    return srcZip
                }
            }

            // Modern JDKs: java.home points directly to JDK
            val srcZipDirect = Path.of(javaHomeProp, "lib", "src.zip")
            if (Files.exists(srcZipDirect)) {
                logger.debug { "Found src.zip at: $srcZipDirect" }
                return srcZipDirect
            }
        }

        logger.warn { "Could not find JDK src.zip. JAVA_HOME=$javaHome" }
        return null
    }

    /**
     * Parse a jrt: URI to extract module name and class path.
     *
     * Examples:
     * - jrt:/java.base/java/util/Date.class -> ("java.base", "java/util/Date")
     * - jrt:/java.sql/java/sql/Connection.class -> ("java.sql", "java/sql/Connection")
     *
     * @return Pair of (moduleName, classPath without .class extension) or null
     */
    fun parseJrtUri(jrtUri: URI): Pair<String, String>? {
        if (jrtUri.scheme != "jrt") {
            return null
        }

        // URI path format: /module.name/package/path/ClassName.class
        val path = jrtUri.path ?: return null
        val parts = path.removePrefix("/").split("/", limit = 2)

        if (parts.size < 2) {
            return null
        }

        val moduleName = parts[0]
        val classPath = parts[1].removeSuffix(".class")

        return moduleName to classPath
    }

    /**
     * Extract a single source file from src.zip.
     *
     * Handles both Java 8 and Java 9+ src.zip structures:
     * - Java 8: java/util/Date.java
     * - Java 9+: java.base/java/util/Date.java
     */
    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private fun extractSourceFromZip(srcZip: Path, moduleName: String, classPath: String, className: String): Path? {
        val outputPath = resolveSafeSourceOutputPath(jdkSourceDir, className.replace('.', '/') + ".java")
            ?: run {
                logger.warn { "Rejected unsafe JDK source output path for className: $className" }
                return null
            }

        val lock = extractionLocks[(className.hashCode() and Int.MAX_VALUE) % extractionLocks.size]
        synchronized(lock) {
            extractedSourceCache.get(className)?.let { cached ->
                if (Files.exists(cached)) {
                    return cached
                }
                extractedSourceCache.remove(className)
            }

            val javaPath = "$classPath.java"
            val possibleEntries = listOf(
                "$moduleName/$javaPath", // Java 9+: java.base/java/util/Date.java
                javaPath, // Java 8: java/util/Date.java
            )

            try {
                ZipFile(srcZip.toFile()).use { zip ->
                    for (entryPath in possibleEntries) {
                        val entry = zip.getEntry(entryPath)
                        if (entry != null && !entry.isDirectory) {
                            if (entry.size > maxEntryBytes) {
                                logger.warn {
                                    "Skipped oversized src.zip entry $entryPath (${entry.size} > $maxEntryBytes bytes)"
                                }
                                return null
                            }

                            val extracted = zip.getInputStream(entry).use { input ->
                                copyBoundedAtomically(input, outputPath, maxEntryBytes)
                            }
                            if (!extracted) {
                                logger.warn {
                                    "Aborted src.zip extraction for $entryPath: exceeded $maxEntryBytes bytes"
                                }
                                return null
                            }

                            logger.debug { "Extracted $className from src.zip entry: $entryPath" }
                            return outputPath
                        }
                    }
                }
            } catch (e: Exception) {
                rethrowIfCancellationOrError(e)
                logger.error { "Failed to extract source from src.zip for $className: ${e.message}" }
            }
        }

        return null
    }

    /**
     * Get statistics about JDK source resolution.
     */
    fun getStatistics(): Map<String, Any> = mapOf(
        "cachedClasses" to extractedSourceCache.size(),
        "jdkSourceDir" to jdkSourceDir.toString(),
        "srcZipLocation" to (findSrcZip()?.toString() ?: "not found"),
    )

    /**
     * Clear the extraction cache.
     */
    @Suppress("TooGenericExceptionCaught")
    fun clearCache(deleteFiles: Boolean = false) {
        if (deleteFiles && Files.exists(jdkSourceDir)) {
            try {
                deleteDirectoryTree(jdkSourceDir)
            } catch (e: Exception) {
                logger.warn { "Failed to delete JDK source cache: ${e.message}" }
            }
        }
        extractedSourceCache.clear()
        logger.info { "Cleared JDK source cache" }
    }
}
