// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins.stubs

import com.github.albertocavalcante.gvy.build.maven.AetherSessionFactory
import io.github.oshai.kotlinlogging.KotlinLogging
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Resolves where generated Jenkins stubs live.
 *
 * Stubs are server-owned derived data, so they are written under the groovy-lsp
 * cache (`~/.groovy-lsp/cache/jenkins-stubs`) instead of the user's workspace.
 * Each workspace gets its own subdirectory keyed by a hash of its normalized
 * absolute path, so concurrent workspaces never share or clobber stubs.
 */
object JenkinsStubsLocation {
    /**
     * JVM system property that replaces the default stubs cache root. Build test
     * tasks set it so test JVMs never write into the real user cache.
     */
    const val CACHE_ROOT_PROPERTY = "groovy.lsp.jenkins.stubsCacheRoot"

    internal const val CACHE_SUBDIR = "jenkins-stubs"
    private val logger = KotlinLogging.logger {}
    private const val HASH_HEX_LENGTH = 16
    private val UNSAFE_NAME_CHARS = Regex("[^A-Za-z0-9._-]")

    /** Default root for all per-workspace stub directories. */
    fun defaultCacheRoot(): Path =
        resolveCacheRoot(System.getProperty(CACHE_ROOT_PROPERTY), AetherSessionFactory::getCacheDirectory)

    /**
     * Returns [override] when it is an absolute path, otherwise the [CACHE_SUBDIR] entry of the
     * groovy-lsp cache. Relative or invalid overrides are rejected with a warning, since they
     * would resolve against the server's working directory (often the user's workspace).
     * [groovyLspCacheDir] is only invoked when no override applies.
     */
    internal fun resolveCacheRoot(override: String?, groovyLspCacheDir: (String) -> Path): Path {
        if (override.isNullOrBlank()) return groovyLspCacheDir(CACHE_SUBDIR)
        val path = try {
            Paths.get(override)
        } catch (e: InvalidPathException) {
            logger.warn(e) { "Ignoring invalid $CACHE_ROOT_PROPERTY=$override" }
            return groovyLspCacheDir(CACHE_SUBDIR)
        }
        if (!path.isAbsolute) {
            logger.warn { "Ignoring relative $CACHE_ROOT_PROPERTY=$override; an absolute path is required" }
            return groovyLspCacheDir(CACHE_SUBDIR)
        }
        return path
    }

    /** Returns the stub directory for [workspaceRoot] under [cacheRoot]. Pure; creates nothing. */
    fun directoryFor(cacheRoot: Path, workspaceRoot: Path): Path {
        val normalized = workspaceRoot.toAbsolutePath().normalize()
        val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toString().toByteArray(Charsets.UTF_8))
        val hash = HexFormat.of().formatHex(digest).take(HASH_HEX_LENGTH)
        val name = normalized.fileName?.toString()?.replace(UNSAFE_NAME_CHARS, "_").orEmpty()
        val key = if (name.isEmpty()) hash else "$name-$hash"
        return cacheRoot.resolve(key)
    }
}
