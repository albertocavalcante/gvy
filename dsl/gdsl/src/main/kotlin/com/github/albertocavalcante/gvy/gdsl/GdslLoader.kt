// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gdsl

import com.github.albertocavalcante.gvy.common.io.ConfinedFiles
import io.github.oshai.kotlinlogging.KotlinLogging
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes

/**
 * Result of loading a GDSL file.
 */
data class GdslLoadResult(val path: String, val content: String? = null, val error: String? = null) {
    val isSuccess: Boolean get() = content != null
    val isFailure: Boolean get() = error != null
}

/**
 * Result of loading multiple GDSL files.
 */
data class GdslLoadResults(val successful: List<GdslLoadResult>, val failed: List<GdslLoadResult>)

/**
 * Loads GDSL (Groovy Domain Specific Language) files for Jenkins pipeline metadata.
 */
class GdslLoader {
    private val logger = KotlinLogging.logger {}

    /**
     * Loads a single GDSL file from the given path.
     */
    @Suppress("TooGenericExceptionCaught")
    fun loadGdslFile(pathString: String): GdslLoadResult = try {
        val path = Paths.get(pathString)
        val refusal = refusalReason(path)
        if (refusal != null) {
            logger.debug { "Not loading GDSL file: $refusal" }
            GdslLoadResult(pathString, error = "$refusal: $pathString")
        } else {
            readGdslContent(path, pathString)
        }
    } catch (e: Exception) {
        logger.warn(e) { "Failed to load GDSL file: $pathString" }
        GdslLoadResult(pathString, error = "Error loading file: ${e.message}")
    }

    private fun readGdslContent(path: Path, pathString: String): GdslLoadResult {
        val content = ConfinedFiles.readBoundedUtf8(path, GdslExecutor.MAX_SOURCE_SIZE.toLong())
        return if (content == null) {
            val reason = "File is not a regular file or is larger than ${GdslExecutor.MAX_SOURCE_SIZE} bytes"
            logger.debug { "Not loading GDSL file: $reason" }
            GdslLoadResult(pathString, error = "$reason: $pathString")
        } else {
            logger.info { "Loaded GDSL file: $pathString (${content.length} characters)" }
            GdslLoadResult(pathString, content = content)
        }
    }

    /**
     * Why [path] is not read, or null to read it. Uses [LinkOption.NOFOLLOW_LINKS] so symbolic
     * links are rejected and oversized files are refused before streaming.
     */
    private fun refusalReason(path: Path): String? {
        val attrs = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            null
        }
        return when {
            attrs == null -> "File not found"
            !attrs.isRegularFile -> "Not a regular file"
            attrs.size() > GdslExecutor.MAX_SOURCE_SIZE -> "File is larger than ${GdslExecutor.MAX_SOURCE_SIZE} bytes"
            else -> null
        }
    }

    /**
     * Loads multiple GDSL files from the given paths.
     */
    fun loadAllGdslFiles(paths: List<String>): GdslLoadResults {
        val results = paths.map { loadGdslFile(it) }
        return GdslLoadResults(
            successful = results.filter { it.isSuccess },
            failed = results.filter { it.isFailure },
        )
    }

    /**
     * Loads GDSL files supporting glob patterns.
     */
    fun loadGdslFilesWithGlob(patterns: List<String>, workspaceRoot: Path): GdslLoadResults {
        val expandedPaths = patterns.flatMap { pattern ->
            expandGlobPattern(pattern, workspaceRoot)
        }
        return loadAllGdslFiles(expandedPaths)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun expandGlobPattern(pattern: String, workspaceRoot: Path): List<String> = try {
        val resolved = ConfinedFiles.resolveConfined(workspaceRoot, pattern)
        if (resolved != null && Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
            listOf(resolved.toString())
        } else {
            emptyList()
        }
    } catch (e: Exception) {
        logger.warn(e) { "Failed to expand GDSL pattern: $pattern" }
        emptyList()
    }
}
