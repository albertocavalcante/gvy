// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.engine.EngineFactory
import com.github.albertocavalcante.gvy.gls.engine.api.LanguageEngine
import com.github.albertocavalcante.gvy.gls.engine.config.EngineConfiguration
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.sources.SourceNavigator
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import com.github.albertocavalcante.gvy.gls.verification.HoverEngineObservation
import io.github.oshai.kotlinlogging.KotlinLogging
import java.net.URLClassLoader
import java.nio.file.Path

/**
 * Manages the lifecycle and configuration of the Groovy language engine.
 * Handles engine re-creation on configuration changes and manages associated worker sessions.
 */
data class LanguageEngineManagerOptions(
    val documentProvider: DocumentProvider? = null,
    val sourceNavigator: SourceNavigator? = null,
    val engineConfig: EngineConfiguration = EngineConfiguration(),
)

class LanguageEngineManager(
    private val compilationService: GroovyCompilationService,
    private val parser: GroovyParserFacade,
    private val parentClassLoader: ClassLoader,
    private val workspaceManager: WorkspaceManager,
    options: LanguageEngineManagerOptions = LanguageEngineManagerOptions(),
) {
    private val logger = KotlinLogging.logger {}

    private val documentProvider: DocumentProvider? = options.documentProvider
    private val sourceNavigator: SourceNavigator? = options.sourceNavigator
    private var engineConfig: EngineConfiguration = options.engineConfig

    private var activeEngineInstance: LanguageEngine? = null
    private val activeEngineLock = Any()

    private var activeClassLoader: LeasedClassLoader? = null
    private val classLoaderLock = Any()

    /**
     * The active language engine instance.
     */
    val activeEngine: LanguageEngine
        get() = synchronized(activeEngineLock) {
            activeEngineInstance ?: createEngine().also { activeEngineInstance = it }
        }

    /** Reads the configured and already-created hover engine under the owner lock without creating one. */
    internal fun observeHoverEngine(): HoverEngineObservation = synchronized(activeEngineLock) {
        val instance = activeEngineInstance
        val actual = instance?.id?.takeIf { it == "native" || it == "core" || it == "rewrite" }
        val state = when {
            instance == null -> "not_instantiated"
            actual == null -> "unknown"
            else -> "known"
        }
        HoverEngineObservation(engineConfig.type.id, state, actual)
    }

    fun updateEngineConfiguration(newConfig: EngineConfiguration) {
        synchronized(activeEngineLock) {
            if (engineConfig != newConfig) {
                logger.info { "Updating engine configuration from ${engineConfig.type.id} to ${newConfig.type.id}" }
                engineConfig = newConfig
                activeEngineInstance = null // Invalidate to force re-creation
            }
        }
    }

    private fun createEngine(): LanguageEngine {
        val config = engineConfig
        logger.info { "Creating language engine: ${config.type.id}" }
        return EngineFactory.create(
            config = config,
            parser = parser,
            compilationService = compilationService,
            documentProvider = documentProvider ?: error("DocumentProvider required for engine"),
            sourceNavigator = sourceNavigator,
        )
    }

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
