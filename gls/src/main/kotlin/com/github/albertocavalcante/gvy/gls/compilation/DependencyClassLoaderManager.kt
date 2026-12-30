// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import io.github.oshai.kotlinlogging.KotlinLogging
import java.net.URLClassLoader
import java.nio.file.Path

/**
 * Manages the leased dependency [URLClassLoader] for workspace classpath lookups.
 *
 * Pins the active loader while readers are inspecting resources so a concurrent
 * [invalidateClassLoader] or classpath update defers closing until the last reader exits.
 */
internal class DependencyClassLoaderManager(
    private val parentClassLoader: ClassLoader,
    private val workspaceManager: WorkspaceManager,
) {
    private val logger = KotlinLogging.logger {}

    private var activeClassLoader: LeasedClassLoader? = null
    private val classLoaderLock = Any()

    /**
     * Pins the dependency classloader for the duration of [block] so a concurrent [invalidateClassLoader]
     * or classpath change cannot close the underlying [URLClassLoader] while [block] is reading resources.
     */
    fun <T> withClassLoader(block: (ClassLoader) -> T): T {
        val lease = acquireClassLoader()
        if (lease == null) return block(parentClassLoader)
        return try {
            block(lease.loader)
        } finally {
            releaseClassLoader(lease)
        }
    }

    private fun acquireClassLoader(): LeasedClassLoader? {
        var toClose: URLClassLoader? = null
        val lease = synchronized(classLoaderLock) {
            val classpath = workspaceManager.getDependencyClasspath()
            if (classpath.isEmpty()) {
                toClose = retireActiveLocked()
                return@synchronized null
            }

            val existing = activeClassLoader
            val selected = if (existing != null && existing.classpath == classpath) {
                existing
            } else {
                toClose = retireActiveLocked()
                logger.info { "Creating URLClassLoader with ${classpath.size} dependencies" }
                val urls = classpath.map { it.toUri().toURL() }.toTypedArray()
                LeasedClassLoader(classpath.toList(), URLClassLoader(urls, parentClassLoader)).also {
                    activeClassLoader = it
                }
            }
            selected.readers++
            selected
        }
        toClose?.let(::closeClassLoader)
        return lease
    }

    private fun releaseClassLoader(lease: LeasedClassLoader) {
        val toClose = synchronized(classLoaderLock) {
            check(lease.readers > 0)
            lease.readers--
            closeCandidateLocked(lease)
        }
        toClose?.let(::closeClassLoader)
    }

    fun invalidateClassLoader() {
        val toClose = synchronized(classLoaderLock) { retireActiveLocked() }
        toClose?.let(::closeClassLoader)
    }

    private fun retireActiveLocked(): URLClassLoader? {
        val current = activeClassLoader ?: return null
        logger.info { "Invalidating ClassLoader" }
        activeClassLoader = null
        current.retired = true
        return closeCandidateLocked(current)
    }

    private fun closeCandidateLocked(lease: LeasedClassLoader): URLClassLoader? {
        if (!lease.retired || lease.readers != 0 || lease.closed) return null
        lease.closed = true
        return lease.loader
    }

    private fun closeClassLoader(loader: URLClassLoader) {
        runCatching { loader.close() }
            .onFailure { throwable ->
                rethrowIfCancellationOrError(throwable)
                logger.warn(throwable) { "Failed to close ClassLoader" }
            }
    }

    private class LeasedClassLoader(
        val classpath: List<Path>,
        val loader: URLClassLoader,
        var readers: Int = 0,
        var retired: Boolean = false,
        var closed: Boolean = false,
    )
}
