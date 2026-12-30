// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap
import java.util.jar.JarFile
import kotlin.io.path.extension

/**
 * Reuses AST transformation names across parses and stub retries. Rebuilds can replace an artifact
 * without changing its size or modification time, so include the filesystem identity when available.
 * In-place writes that restore all timestamps can still be indistinguishable from an unchanged file.
 */
internal class AstTransformationScanner(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val onJarOpened: (Path) -> Unit = {},
    private val onScan: (List<Path>) -> Unit = {},
) {
    private val logger = KotlinLogging.logger {}
    private val jarCache = ConcurrentHashMap<ArtifactKey, Set<String>>()
    private val directoryCache = ConcurrentHashMap<ArtifactKey, Set<String>>()

    private data class ArtifactKey(
        val path: Path,
        val fileKey: Any?,
        val created: FileTime,
        val modified: FileTime,
        val size: Long,
    ) {
        constructor(path: Path, attrs: BasicFileAttributes) : this(
            path.toAbsolutePath().normalize(),
            attrs.fileKey(),
            attrs.creationTime(),
            attrs.lastModifiedTime(),
            attrs.size(),
        )
    }

    fun scan(classpath: List<Path>): Set<String> {
        onScan(classpath)
        if (classpath.isEmpty()) return emptySet()
        val transformNames = mutableSetOf<String>()
        for (path in classpath) {
            scanEntry(path, transformNames)
        }
        return transformNames
    }

    private fun scanEntry(path: Path, names: MutableSet<String>) {
        try {
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java)
            when {
                attrs.isRegularFile && path.extension.equals("jar", ignoreCase = true) -> {
                    names += scanJarCached(path, attrs)
                }

                attrs.isDirectory -> {
                    names += scanDirectoryCached(path)
                }
            }
        } catch (expected: IOException) {
            logger.debug { "Failed to scan $path for transformations: ${expected.message}" }
        } catch (expected: SecurityException) {
            logger.debug { "Failed to scan $path for transformations: ${expected.message}" }
        }
    }

    private fun scanJarCached(jarPath: Path, attrs: BasicFileAttributes): Set<String> {
        val key = ArtifactKey(jarPath, attrs)
        jarCache[key]?.let { return it }

        val scanned = readJarTransformations(jarPath)
        storeBounded(jarCache, key, scanned)
        return scanned
    }

    private fun scanDirectoryCached(dirPath: Path): Set<String> {
        val serviceFile = dirPath.resolve(AST_TRANSFORMATION_SERVICE_FILE)
        if (!Files.isRegularFile(serviceFile)) return emptySet()

        val attrs = Files.readAttributes(serviceFile, BasicFileAttributes::class.java)
        val key = ArtifactKey(serviceFile, attrs)
        directoryCache[key]?.let { return it }

        val scanned = Files.readAllLines(serviceFile)
            .map { it.substringBefore(SERVICE_FILE_COMMENT_CHAR).trim() }
            .filter { it.isNotBlank() }
            .toSet()
            .ifEmpty { emptySet() }
        storeBounded(directoryCache, key, scanned)
        return scanned
    }

    private fun readJarTransformations(jarPath: Path): Set<String> {
        onJarOpened(jarPath)
        return JarFile(jarPath.toFile()).use { jar ->
            val entry = jar.getEntry(AST_TRANSFORMATION_SERVICE_FILE) ?: return@use emptySet()
            jar.getInputStream(entry).bufferedReader().useLines { lines ->
                lines.map { it.substringBefore(SERVICE_FILE_COMMENT_CHAR).trim() }
                    .filter { it.isNotBlank() }
                    .toSet()
                    .ifEmpty { emptySet() }
            }
        }
    }

    private fun storeBounded(cache: ConcurrentHashMap<ArtifactKey, Set<String>>, key: ArtifactKey, value: Set<String>) {
        if (cache.size >= maxEntries) {
            cache.clear()
        }
        cache.putIfAbsent(key, value)
    }

    companion object {
        private const val DEFAULT_MAX_ENTRIES = 2_048
        private const val SERVICE_FILE_COMMENT_CHAR = '#'
        val shared = AstTransformationScanner()
    }
}
