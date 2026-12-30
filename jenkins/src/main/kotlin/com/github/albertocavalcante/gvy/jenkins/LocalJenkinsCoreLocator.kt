// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

@file:Suppress(
    "TooGenericExceptionCaught", // XML parsing and filesystem probing use catch-all for resilience
    "ReturnCount", // Multiple early returns are clearer in search/resolution methods
    "NestedBlockDepth", // Maven repository resolution has inherent complexity
)

package com.github.albertocavalcante.gvy.jenkins

import io.github.oshai.kotlinlogging.KLogger
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

private val VERSION_SEPARATOR = Regex("[.-]")

/**
 * Attempts to find a jenkins-core JAR in the local Maven repository.
 * Uses proper Maven repository detection supporting:
 * - M2_REPO environment variable
 * - Custom localRepository in settings.xml
 * - Cross-platform default paths
 */
internal fun findLocalJenkinsCore(logger: KLogger, mavenRepositoryLookupOverride: (() -> Path?)?): Path? {
    try {
        // A supplied lookup returning null represents an absent repository, without machine-specific fallback.
        val mavenRepo = if (mavenRepositoryLookupOverride != null) {
            mavenRepositoryLookupOverride.invoke()
        } else {
            resolveMavenRepository(logger)
        }
        if (mavenRepo == null) {
            logger.debug { "Could not determine Maven repository location" }
            return null
        }

        val jenkinsCorePath = mavenRepo.resolve("org/jenkins-ci/main/jenkins-core")
        logger.info { "Looking for jenkins-core in: $jenkinsCorePath" }

        if (!Files.exists(jenkinsCorePath)) {
            logger.debug { "jenkins-core directory not found at $jenkinsCorePath" }
            return null
        }

        // Find the latest version directory (prefer semantic versioning)
        val versionDir = Files.list(jenkinsCorePath).use { stream ->
            stream.filter { Files.isDirectory(it) }
                .max { p1, p2 -> compareVersions(p1.fileName.toString(), p2.fileName.toString()) }
                .orElse(null)
        }

        if (versionDir == null) {
            logger.warn { "No version directories found in $jenkinsCorePath" }
            return null
        }
        logger.info { "Selected jenkins-core version: ${versionDir.fileName}" }

        // Find the main jar (not sources/javadoc)
        val jar = Files.list(versionDir).use { stream ->
            stream.filter { path ->
                val name = path.fileName.toString()
                name.endsWith(".jar") &&
                    !name.endsWith("-sources.jar") &&
                    !name.endsWith("-javadoc.jar") &&
                    !name.endsWith("-tests.jar")
            }
                .findFirst()
                .orElse(null)
        }

        if (jar == null) {
            logger.warn { "No JAR found in $versionDir" }
            return null
        }

        logger.info { "Found jenkins-core JAR: $jar" }
        return jar
    } catch (e: Exception) {
        logger.warn(e) { "Failed to lookup local jenkins-core" }
        return null
    }
}

/**
 * Resolves the Maven local repository path using standard Maven resolution order:
 * 1. M2_REPO environment variable
 * 2. localRepository in ~/.m2/settings.xml
 * 3. Default: ~/.m2/repository
 */
private fun resolveMavenRepository(logger: KLogger): Path? {
    // 1. Check M2_REPO environment variable
    val m2RepoEnv = System.getenv("M2_REPO")
    if (!m2RepoEnv.isNullOrBlank()) {
        val envPath = Paths.get(m2RepoEnv)
        if (Files.exists(envPath)) {
            logger.debug { "Using M2_REPO environment variable: $envPath" }
            return envPath
        }
    }

    // Get user home (works cross-platform)
    val userHome = System.getProperty("user.home") ?: return null
    val m2Dir = Paths.get(userHome, ".m2")

    // 2. Check settings.xml for localRepository using proper XML parsing
    val settingsFile = m2Dir.resolve("settings.xml").toFile()
    if (settingsFile.exists()) {
        try {
            val dbf = DocumentBuilderFactory.newInstance().apply {
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
                isXIncludeAware = false
                isExpandEntityReferences = false
            }
            val db = dbf.newDocumentBuilder()
            val nodeList = db.parse(settingsFile).getElementsByTagName("localRepository")
            if (nodeList.length > 0) {
                val repoPath = nodeList.item(0).textContent.trim()
                val customPath = Paths.get(repoPath)
                if (Files.exists(customPath)) {
                    logger.debug { "Using localRepository from settings.xml: $customPath" }
                    return customPath
                }
            }
        } catch (e: Exception) {
            logger.debug { "Could not parse settings.xml: ${e.message}" }
        }
    }

    // 3. Default location
    val defaultRepo = m2Dir.resolve("repository")
    if (Files.exists(defaultRepo)) {
        logger.debug { "Using default Maven repository: $defaultRepo" }
        return defaultRepo
    }

    return null
}

/**
 * Compares version strings with semantic versioning awareness.
 */
private fun compareVersions(v1: String, v2: String): Int {
    val parts1 = v1.split(VERSION_SEPARATOR)
    val parts2 = v2.split(VERSION_SEPARATOR)

    for (i in 0 until maxOf(parts1.size, parts2.size)) {
        val p1 = parts1.getOrNull(i)?.toIntOrNull() ?: 0
        val p2 = parts2.getOrNull(i)?.toIntOrNull() ?: 0
        if (p1 != p2) return p1.compareTo(p2)
    }
    return 0
}
