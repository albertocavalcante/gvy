// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.groovylsp.bsp.resolver

import io.github.oshai.kotlinlogging.KotlinLogging
import java.nio.file.Path
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * A thread-safe caching wrapper for [ClassPathResolver] that invalidates the cache
 * when the build file version changes.
 *
 * This resolver wraps another resolver and caches its results until the
 * [currentBuildFileVersion] changes, at which point the cache is invalidated
 * and the underlying resolver is queried again.
 *
 * Thread safety is guaranteed through read-write locks:
 * - Multiple threads can read cached values concurrently
 * - Cache updates are synchronized with exclusive write locks
 *
 * Example usage:
 * ```kotlin
 * val expensiveResolver = BspResolver(workspace)
 * val cachedResolver = CachedResolver(expensiveResolver)
 *
 * // First call: queries underlying resolver
 * val classpath1 = cachedResolver.classpath
 *
 * // Second call: returns cached result (if version unchanged)
 * val classpath2 = cachedResolver.classpath
 * ```
 *
 * @property delegate The underlying resolver to cache
 */
class CachedResolver(private val delegate: ClassPathResolver) : ClassPathResolver {

    private val logger = KotlinLogging.logger {}
    private val lock = ReentrantReadWriteLock()

    private data class CacheSnapshot(
        val classpath: Set<ClassPathEntry>,
        val buildScriptClasspath: Set<Path>,
        val version: Long,
    )

    private var cached: CacheSnapshot? = null

    override val classpath: Set<ClassPathEntry>
        get() = snapshot().classpath

    override val buildScriptClasspath: Set<Path>
        get() = snapshot().buildScriptClasspath

    override val currentBuildFileVersion: Long
        get() = delegate.currentBuildFileVersion

    /** Read the cache and capture its complete value under one lock. */
    private fun snapshot(): CacheSnapshot {
        lock.read {
            val existing = validSnapshot()
            if (existing != null) return existing
        }
        // Another reader may have refreshed the cache before we acquired the write lock.
        return lock.write {
            validSnapshot() ?: refreshSnapshot()
        }
    }

    /** A version of -1 is never cached for subsequent lookups. Call within a lock. */
    private fun validSnapshot(): CacheSnapshot? {
        val delegateVersion = delegate.currentBuildFileVersion
        return cached?.takeIf { it.version != -1L && it.version == delegateVersion }
    }

    /** Publish only after both delegated queries succeed. Call within the write lock. */
    private fun refreshSnapshot(): CacheSnapshot {
        val delegateVersion = delegate.currentBuildFileVersion
        logger.debug { "Invalidating cache: version changed from ${cached?.version ?: -1L} to $delegateVersion" }

        val refreshed = CacheSnapshot(delegate.classpath, delegate.buildScriptClasspath, delegateVersion)
        cached = refreshed
        logger.debug {
            "Cache refreshed: ${refreshed.classpath.size} classpath entries, " +
                "${refreshed.buildScriptClasspath.size} build script entries"
        }
        return refreshed
    }

    /**
     * Manually clears the cache, forcing the next access to re-query the delegate.
     *
     * This is useful for testing or forcing a refresh even when the version
     * hasn't changed.
     */
    fun clearCache() {
        lock.write {
            logger.debug { "Manually clearing cache" }
            cached = null
        }
    }
}
