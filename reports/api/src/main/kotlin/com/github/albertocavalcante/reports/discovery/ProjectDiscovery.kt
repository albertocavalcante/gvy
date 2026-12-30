// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.reports.discovery

import com.github.albertocavalcante.reports.xml.XmlUtils
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

private val logger = KotlinLogging.logger {}

/**
 * Utilities for discovering project structure (Maven modules, Gradle subprojects).
 *
 * Extracted from duplicated code in JaCoCo and Surefire parsers.
 */
object ProjectDiscovery {
    private const val MAX_POM_BYTES = 2L * 1024 * 1024
    private val EXCLUDED_GRADLE_DIRS = setOf("build", ".gradle")

    /**
     * Discover Maven submodules from pom.xml, confining entries to [workspaceRoot].
     *
     * @param workspaceRoot The root directory of the workspace
     * @return List of module names defined in pom.xml inside [workspaceRoot], or empty list if none found
     */
    fun discoverMavenModules(workspaceRoot: File): List<String> {
        val pomPath = workspaceRoot.toPath().resolve("pom.xml")
        if (!Files.isRegularFile(pomPath, LinkOption.NOFOLLOW_LINKS)) return emptyList()

        return try {
            if (Files.size(pomPath) > MAX_POM_BYTES) {
                logger.warn { "Skipping oversized pom.xml at $pomPath" }
                return emptyList()
            }
            val rootPath = workspaceRoot.toPath().toAbsolutePath().normalize()
            val realRoot = runCatching { rootPath.toRealPath() }.getOrDefault(rootPath)
            val dBuilder = XmlUtils.createSecureDocumentBuilder()
            val doc = dBuilder.parse(pomPath.toFile())
            doc.documentElement.normalize()

            val moduleNodes = doc.getElementsByTagName("module")
            (0 until moduleNodes.length).mapNotNull { i ->
                val raw = moduleNodes.item(i).textContent?.trim()?.takeIf { it.isNotEmpty() }
                raw?.takeIf { isConfinedModule(rootPath, realRoot, it) }
            }
        } catch (
            // Catch all XML parsing errors and return empty list
            @Suppress("TooGenericExceptionCaught")
            e: Exception,
        ) {
            logger.warn(e) { "Failed to parse pom.xml for modules" }
            emptyList()
        }
    }

    private fun isConfinedModule(rootPath: Path, realRoot: Path, module: String): Boolean {
        val candidate = runCatching { Path.of(module) }.getOrNull() ?: return false
        val normalized = rootPath.resolve(candidate).normalize()
        val lexicallyConfined = !candidate.isAbsolute && normalized.startsWith(rootPath) && normalized != rootPath
        return lexicallyConfined && isTargetConfined(normalized, realRoot)
    }

    private fun isTargetConfined(normalized: Path, realRoot: Path): Boolean {
        var cursor: Path? = normalized
        while (cursor != null && !Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
            cursor = cursor.parent
        }
        val realAncestor = cursor?.let { runCatching { it.toRealPath() }.getOrNull() }
        val confined = realAncestor != null && realAncestor.startsWith(realRoot)
        return confined && (cursor != normalized || realAncestor != realRoot)
    }

    /**
     * Find Gradle subprojects by looking for build.gradle or build.gradle.kts files.
     *
     * @param workspaceRoot The root directory of the workspace
     * @return List of directories containing Gradle build files
     */
    fun findGradleSubprojects(workspaceRoot: File): List<File> = workspaceRoot.listFiles()
        ?.filter {
            Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) && it.name !in EXCLUDED_GRADLE_DIRS
        }
        ?.filter { File(it, "build.gradle").exists() || File(it, "build.gradle.kts").exists() }
        ?: emptyList()
}
