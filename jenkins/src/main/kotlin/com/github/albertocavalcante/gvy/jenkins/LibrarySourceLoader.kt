// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile

/**
 * Loads and extracts source files from Jenkins shared library source JARs.
 * Extracts sources to a temporary directory for compilation and navigation.
 *
 * ## Resource Cleanup
 * This class implements [Closeable] for optional explicit cleanup of the temporary extraction directory.
 * However, the primary cleanup mechanism is a JVM shutdown hook registered in [init], which ensures
 * resources are freed when the application terminates normally.
 *
 * Consumers of this class (e.g., [JenkinsWorkspaceManager]) are not required to call [close] explicitly,
 * as the shutdown hook provides automatic cleanup. The [Closeable] implementation is provided for cases
 * where explicit, early cleanup is desired (e.g., in tests or when creating multiple instances).
 */
class LibrarySourceLoader : Closeable {
    private val logger = KotlinLogging.logger {}
    private val extractionDir: Path = Files.createTempDirectory("jenkins-lib-sources")

    init {
        // Clean up on JVM shutdown - this is the primary cleanup mechanism
        Runtime.getRuntime().addShutdownHook(
            Thread {
                cleanupExtractionDirectory()
            },
        )
    }

    private fun cleanupExtractionDirectory() {
        safeDeleteDirectory(extractionDir) { e ->
            logger.warn(e) { "Failed to clean up library source extraction directory" }
        }
    }

    /**
     * Implements Closeable for optional explicit cleanup of temporary directory.
     * Note: The shutdown hook registered in init() is the primary cleanup mechanism.
     * This method is provided for cases where early cleanup is desired.
     */
    override fun close() {
        cleanupExtractionDirectory()
    }

    /**
     * Extracts source files from a shared library source JAR.
     *
     * @param library The shared library configuration
     * @return Path to the extracted source directory, or null if extraction failed
     */
    fun extractSources(library: SharedLibrary): Path? {
        val sourcesJar = library.sourcesJar ?: return null

        val sourcesPath = parseSourcesPath(sourcesJar) ?: return null

        if (!Files.exists(sourcesPath) || !Files.isRegularFile(sourcesPath)) {
            logger.debug { "Sources JAR not found: $sourcesJar" }
            return null
        }

        val targetDir = resolveConfined(extractionDir, library.name)
        if (targetDir == null) {
            logger.warn {
                "Refusing shared library name that is not a plain directory name inside the extraction directory"
            }
            return null
        }

        // Skip extraction if already extracted
        if (Files.exists(targetDir) && Files.isDirectory(targetDir)) {
            logger.debug { "Sources already extracted for library: ${library.name}" }
            return targetDir
        }

        return performExtraction(sourcesPath, targetDir, library.name)
    }

    private fun parseSourcesPath(sourcesJar: String): Path? = try {
        Path.of(sourcesJar)
    } catch (e: java.nio.file.InvalidPathException) {
        logger.warn(e) { "Invalid sources JAR path: $sourcesJar" }
        null
    }

    private fun performExtraction(sourcesPath: Path, targetDir: Path, libraryName: String): Path? = try {
        Files.createDirectories(targetDir)
        extractJarContents(sourcesPath, targetDir)
        logger.info { "Extracted sources for library '$libraryName' to $targetDir" }
        targetDir
    } catch (e: java.io.IOException) {
        logger.error(e) { "Failed to extract sources for library '$libraryName'" }
        cleanupPartialExtraction(targetDir)
        null
    }

    private fun cleanupPartialExtraction(targetDir: Path) {
        safeDeleteDirectory(targetDir) { e ->
            logger.warn(e) { "Failed to clean up partial extraction" }
        }
    }

    /**
     * Extracts .groovy and .java files from a JAR to a target directory.
     * Includes Zip Slip protection to prevent path traversal attacks.
     */
    private fun extractJarContents(jarPath: Path, targetDir: Path) {
        val normalizedTargetDir = targetDir.normalize()

        JarFile(jarPath.toFile()).use { jar ->
            jar.entries().asSequence()
                .filter { entry -> isSourceFile(entry.name) && !entry.isDirectory }
                .mapNotNull { entry ->
                    validateAndResolve(entry.name, normalizedTargetDir).getOrNull()?.let {
                        entry to it
                    }
                }
                .forEach { (entry, targetFile) ->
                    Files.createDirectories(targetFile.parent)
                    jar.getInputStream(entry).use { input ->
                        Files.copy(input, targetFile)
                    }
                }
        }
    }

    /**
     * Validates that the resolved path stays within the target directory (Zip Slip protection).
     * Returns Either.Left with error message if path traversal detected, Either.Right with safe path otherwise.
     */
    private fun validateAndResolve(entryName: String, targetDir: Path): Either<String, Path> {
        val targetFile = targetDir.resolve(entryName).normalize()
        return if (targetFile.startsWith(targetDir)) {
            targetFile.right()
        } else {
            logger.warn { "Zip Slip attack detected: $entryName attempts to escape extraction directory" }
            "Path traversal detected: $entryName".left()
        }
    }

    /**
     * Gets all currently extracted library source directories.
     * Uses .use {} to properly close the directory stream.
     */
    fun getExtractedSourceRoots(): List<Path> = if (Files.exists(extractionDir)) {
        Files.list(extractionDir).use { stream ->
            stream.filter { Files.isDirectory(it) }.toList()
        }
    } else {
        emptyList()
    }

    /**
     * Clears all extracted sources (useful for testing or re-extraction).
     */
    fun clearExtractedSources() {
        try {
            if (Files.exists(extractionDir)) {
                deleteDirectoryContents(extractionDir)
            }
            Files.createDirectories(extractionDir)
        } catch (e: java.io.IOException) {
            logger.warn(e) { "Failed to clear extracted sources" }
        }
    }

    private fun deleteDirectoryContents(directory: Path) {
        Files.walk(directory).use { stream ->
            stream.sorted(Comparator.reverseOrder())
                .forEach { Files.deleteIfExists(it) }
        }
    }

    /**
     * Safely deletes a directory if it exists, calling onError if deletion fails.
     */
    private inline fun safeDeleteDirectory(directory: Path, onError: (java.io.IOException) -> Unit) {
        if (!Files.exists(directory)) return
        try {
            deleteDirectoryContents(directory)
        } catch (e: java.io.IOException) {
            onError(e)
        }
    }

    companion object {
        private val SOURCE_EXTENSIONS = listOf(".groovy", ".java")

        /**
         * Checks if a file name has a source code extension.
         */
        private fun isSourceFile(name: String): Boolean = SOURCE_EXTENSIONS.any { name.endsWith(it, ignoreCase = true) }
    }
}
